import assert from 'node:assert/strict';
import { readFile, writeFile } from 'node:fs/promises';
import { gzipSync } from 'node:zlib';
import nbt from 'prismarine-nbt';
import { expect, test } from '@drownek/plugwright';
import { Vec3 } from 'vec3';
import { clickAction, shiftSwap, swapHands, waitForQa } from './qa.js';
const pause = ms => new Promise(resolve => setTimeout(resolve, ms));
// Component patches are keyed by type; native save/login may reorder their wire entries.
const itemState = i => i && {name:i.name,count:i.count,nbt:i.nbt,components:[...(i.components??[])].sort((a,b)=>a.type.localeCompare(b.type))};
const items = p => JSON.stringify(p.bot.inventory.slots.map(itemState));
async function until(probe, message, timeout=20000) {
  const end=Date.now()+timeout;
  do { const result=await probe(); if(result)return result; await pause(100); } while(Date.now()<end);
  assert.fail(message);
}
async function ready() {
  await until(async()=> {
    const log=await readFile(new URL('../../../build/plugwright-host/logs/latest.log',import.meta.url),'utf8');
    assert.ok(!/ArcEvents startup preparation failed closed|ArcEvents failed closed during startup/.test(log),'ArcEvents failed closed during startup; inspect native log');
    assert.doesNotMatch(log, /ArcEvents apocalypse world-start .* failed/);
    return /ArcEvents Apocalypse ready world=\S+ generator=apocalypse-original-v1/.test(log);
  }, 'ArcEvents startup did not finish',60000);
}
async function qa(admin) {
  const since=admin.getMessageBufferIndex();let requestedAt=0;
  const line=await until(()=>{
    const response=admin.messageBuffer.slice(since).find(x=>x.startsWith('ARCEVENTS_APOCALYPSE '));
    if(response)return response;
    if(Date.now()-requestedAt>=250){admin.chat('/arcevents apocalypse qa');requestedAt=Date.now();}
    return null;
  },'Admin QA did not return typed Apocalypse state after joining',10000);
  return Object.fromEntries([...line.matchAll(/ ([a-z_]+)=(\S+)/g)].map(([,k,v])=>[k,v]));
}
async function players(admin,n) { await until(async()=> (await qa(admin)).players===String(n),`Expected ${n} apocalypse players`,30000); }
async function teleport(admin,player,x,y,z) {
  admin.chat(`/execute at ${player.username} run tp ${player.username} ${x} ${y} ${z}`);
  await until(()=>player.bot.entity.position.distanceTo(new Vec3(x,y,z))<1,'Native teleport did not arrive');
}
// Disposable native player.dat setup: reproduce Paper loading a player in its fallback world.
async function reconnectFromFallbackWorld(player, admin) {
  const uuid=player.bot.player.uuid;
  assert.match(uuid,/^[a-f0-9-]{36}$/);
  player.bot.quit(); await players(admin,0);
  const since=admin.getMessageBufferIndex(); admin.chat('/save-all flush');
  await expect(admin).toHaveReceivedMessage(/Saved the game/,{since,timeout:15000});
  const world = new URL('../../../build/plugwright-host/world/', import.meta.url);
  const file = new URL(`players/data/${uuid}.dat`, world);
  const {parsed}=await nbt.parse(await readFile(file));
  assert.ok(parsed.value.BukkitValues?.value['arcevents:apocalypse_session'],'Native session marker was not saved with expedition');
  const { parsed: metadata } = await nbt.parse(await readFile(
    new URL('dimensions/minecraft/overworld/data/paper/metadata.dat', world)));
  const uid = metadata.value.data.value.uuid;
  assert.equal(uid.type, 'intArray');
  assert.equal(uid.value.length, 4);
  parsed.value.WorldUUIDMost.value = uid.value.slice(0, 2);
  parsed.value.WorldUUIDLeast.value = uid.value.slice(2);
  parsed.value.Dimension.value='minecraft:overworld';
  parsed.value.Pos.value.value=[.5,-60,.5];
  await writeFile(file,gzipSync(nbt.writeUncompressed(parsed)));
  await player.rejoin({timeout:30000});
}
async function resumeAfterLogin(player,admin,origin,expedition,position) {
  await until(async()=>items(player)===origin && (await qa(admin)).busy==='0','Login did not restore the original inventory');
  await players(admin,0);
  player.chat('/arcevents apocalypse');
  await players(admin,1);
  await until(()=>items(player)===expedition,'Explicit re-entry changed the expedition inventory');
  await until(()=>player.bot.entity.position.distanceTo(position)<2,'Explicit re-entry lost the last expedition position');
}
test('Apocalypse preserves separate inventories through native loot, reconnect and repeated leave',async({player,createPlayer})=>{
  await ready(); const admin=await createPlayer({username:`ApocQA${Math.floor(Math.random()*100000)}`}); await admin.makeOp();
  admin.chat(`/give ${player.username} minecraft:diamond[custom_name='{"text":"Apocalypse-origin"}'] 3`);
  await expect(admin).toHaveReceivedMessage(/Gave/);
  admin.chat(`/item replace entity ${player.username} armor.head with minecraft:golden_helmet`);
  admin.chat(`/item replace entity ${player.username} weapon.offhand with minecraft:shield`);
  await until(()=>player.bot.inventory.slots[5]?.name==='golden_helmet'&&player.bot.inventory.slots[45]?.name==='shield','Native fixture items did not arrive');
  const origin=items(player);
  try {
    player.chat('/arcevents apocalypse'); await players(admin,1);
    assert.ok(!player.bot.inventory.items().some(i=>i.name==='diamond'),'Origin items leaked into expedition');
    assert.ok(player.bot.inventory.items().some(i=>i.name==='iron_axe'),'Starter tools missing');
    const sourceState=await qa(admin);
    assert.equal(sourceState.generation,'apocalypse-original-v1','The native world did not use source structures');
    assert.ok(player.bot.entity.position.distanceTo(new Vec3(Number(sourceState.spawn_x)+.5,Number(sourceState.spawn_y),Number(sourceState.spawn_z)+.5))<2,'Spawn differs from source spawnpoint_entity');
    const mark=admin.getMessageBufferIndex(); admin.chat('/arcevents apocalypse markers LOOT');
    await expect(admin).toHaveReceivedMessage(/^ARCEVENTS_APOCALYPSE_MARKER /,{since:mark,timeout:15000});
    const line=admin.messageBuffer.slice(mark).find(x=>x.startsWith('ARCEVENTS_APOCALYPSE_MARKER '));
    const chest=Object.fromEntries([...line.matchAll(/ ([xyz])=(-?\d+)/g)].map(([,k,v])=>[k,Number(v)]));
    await teleport(admin,player,chest.x+.5,chest.y+1,chest.z+.5);
    const at=new Vec3(chest.x,chest.y,chest.z);
    await until(()=>['chest','barrel','trapped_chest'].includes(player.bot.blockAt(at)?.name),'Original supply container missing');
    // Reproduce the previous version's stocked flag and preserve a pre-existing player item.
    const migrate=admin.getMessageBufferIndex();
    admin.chat(`/execute in minecraft:arcevents_apocalypse_v2 run data merge block ${chest.x} ${chest.y} ${chest.z} {Items:[{Slot:26b,id:"minecraft:diamond",count:1}],PublicBukkitValues:{"arcevents:apocalypse_stocked":1b}}`);
    await expect(admin).toHaveReceivedMessage(/Modified block data/,{since:migrate,timeout:10000});
    const container=await player.bot.openContainer(player.bot.blockAt(at));
    assert.ok(container.containerItems().some(i=>i.name==='diamond'&&i.count===1),'Source migration removed pre-existing items');
    assert.ok(container.containerItems().some(i=>i.name!=='diamond'),'Legacy stocked flag suppressed the one-time source batch');
    const supply=container.containerItems()[0]; assert.ok(supply,'Original container did not receive its finite expedition supply');
    await container.withdraw(supply.type,null,1);
    const remaining=JSON.stringify(container.slots.slice(0,container.inventoryStart).map(itemState)); container.close();
    await pause(200); const expedition=items(player);
    const position=player.bot.entity.position.clone();
    await player.rejoin({timeout:30000});
    await resumeAfterLogin(player,admin,origin,expedition,position);
    await reconnectFromFallbackWorld(player,admin);
    await resumeAfterLogin(player,admin,origin,expedition,position);
    player.chat('/arcevents leave'); await players(admin,0); await until(()=>items(player)===origin,'Origin inventory was not restored exactly');
    player.chat('/arcevents apocalypse leave'); await pause(300); assert.equal((await qa(admin)).busy,'0','Repeated leave locked player');
    player.chat('/arcevents apocalypse'); await players(admin,1); await until(()=>items(player)===expedition,'Re-entry did not resume saved expedition');
    await teleport(admin,player,chest.x+.5,chest.y+1,chest.z+.5);
    await until(()=>['chest','barrel','trapped_chest'].includes(player.bot.blockAt(at)?.name),'Re-entry source container chunk did not arrive');
    const again=await player.bot.openContainer(player.bot.blockAt(at));
    assert.equal(JSON.stringify(again.slots.slice(0,again.inventoryStart).map(itemState)),remaining,'Reopening changed the source container'); again.close();
    player.chat('/arcevents leave'); await players(admin,0); await until(()=>items(player)===origin,'Second exit changed origin inventory');
    console.log('[Apocalypse native] restored origin and finite supplies verified, including explicit resume after fallback login');
  } finally { player.chat('/arcevents leave'); }
});

test('Apocalypse refuses queued entry and starts independent cooperative hordes at reference day ten',async({player,createPlayer})=>{
  await ready(); const admin=await createPlayer({username:`HordeQA${Math.floor(Math.random()*100000)}`}); const peer=await createPlayer({username:`HordePeer${Math.floor(Math.random()*100000)}`}); await admin.makeOp();
  const origin=items(player), peerOrigin=items(peer);
  try {
    player.chat('/arcevents join'); await expect(player).toHaveReceivedMessage(/You joined the queue/);
    player.chat('/arcevents apocalypse'); await expect(player).toHaveReceivedMessage(/already|queue|another/i);
    await pause(400); assert.equal((await qa(admin)).players,'0'); assert.equal(items(player),origin,'Queue rejection changed inventory');
    player.chat('/arcevents leave'); await waitForQa(admin,'status',{queue:0});
    player.chat('/arcevents apocalypse'); peer.chat('/arcevents apocalypse'); await players(admin,2);
    await teleport(admin,player,.5,72,-30.5); await teleport(admin,peer,10.5,72,-30.5);
    admin.chat('/arcevents apocalypse time 250000');
    await until(async()=> Number((await qa(admin)).hordes)>=2,'Per-player day-ten hordes did not start',20000);
    await until(async()=> Number((await qa(admin)).enemies)>0,'Committed horde did not produce native actors',30000);
    const mobs=()=>Object.values(player.bot.entities).filter(e=>e.name==='zombie');
    await until(()=>mobs().length>0,'Native zombie was not visible near survivors',20000);
    assert.ok(player.bot.health>0&&peer.bot.health>0,'Cooperative survivors died before first wave');
    console.log('[Apocalypse native] two personal hordes active; live zombie entity packets observed');
  } finally {
    player.chat('/arcevents leave'); peer.chat('/arcevents leave');
    await players(admin,0); await until(()=>items(player)===origin&&items(peer)===peerOrigin,'Co-op exit did not restore both origins');
  }
});

test('Apocalypse original bunker spawner emits native guards at its source position',async({player,createPlayer})=>{
  await ready(); const admin=await createPlayer({username:`BunkerQA${Math.floor(Math.random()*100000)}`}); await admin.makeOp(); const origin=items(player);
  try {
    player.chat('/arcevents apocalypse'); await players(admin,1);
    const since=admin.getMessageBufferIndex(); admin.chat('/arcevents apocalypse markers BUNKER_SPAWNER');
    await expect(admin).toHaveReceivedMessage(/^ARCEVENTS_APOCALYPSE_MARKER /,{since,timeout:15000});
    const line=admin.messageBuffer.slice(since).find(x=>x.startsWith('ARCEVENTS_APOCALYPSE_MARKER '));
    const m=Object.fromEntries([...line.matchAll(/ ([xyz])=(-?\d+)/g)].map(([,k,v])=>[k,Number(v)]));
    admin.chat(`/execute in minecraft:arcevents_apocalypse_v2 run tp ${player.username} ${m.x+.5} ${m.y+1} ${m.z+.5}`);
    await until(()=>player.bot.entity.position.distanceTo(new Vec3(m.x+.5,m.y+1,m.z+.5))<1,'Original bunker teleport failed',30000);
    await until(()=>player.bot.blockAt(new Vec3(m.x,m.y,m.z))?.name==='copper_grate','Source placer did not create its native spawner',30000);
    await until(async()=>Number((await qa(admin)).bunker_enemies)>0,'Original proximity spawner did not produce a native guard',40000);
    await until(()=>Object.values(player.bot.entities).some(e=>e.name==='zombie'&&e.position.distanceTo(player.bot.entity.position)<35),'Native source guard packets were not observed',10000);
    assert.equal((await qa(admin)).tile_failures,'0','Original sign/head/banner hydration failed');
    console.log('[Apocalypse original] source spawner position, native guard and decorative data verified');
  } finally {
    player.chat('/arcevents leave'); await players(admin,0); await until(()=>items(player)===origin,'Original bunker exit did not restore origin');
  }
});

function watchApocalypseDialogs(player) {
  const result={screens:[],clears:0};
  const show=({dialog})=>result.screens.push(dialog.data?nbt.simplify(dialog.data):{});
  const clear=()=>result.clears++;
  player.bot._client.on('show_dialog',show);
  player.bot._client.on('clear_dialog',clear);
  result.stop=()=>{
    player.bot._client.removeListener('show_dialog',show);
    player.bot._client.removeListener('clear_dialog',clear);
  };
  return result;
}
function apocButtons(value) {
  if(!value||typeof value!=='object')return[];
  if(value.action?.id&&value.label)return[value];
  return Object.values(value).flatMap(apocButtons);
}
const apocButton=(screen,id)=>apocButtons(screen).find(x=>x.action.id.endsWith(`/${id}`));
function nativePdc(value,key) {
  if(!value||typeof value!=='object')return undefined;
  if(Object.hasOwn(value,key)) {const found=value[key];return found&&typeof found==='object'&&'value' in found?found.value:found;}
  for(const child of Object.values(value)){const found=nativePdc(child,key);if(found!==undefined)return found;}
  return undefined;
}
function apocClick(player,screen,id) {
  const button=apocButton(screen,id);assert.ok(button,`Missing native ${id} button`);
  clickAction(player, button);
}

test('Apocalypse admin dialog previews a world reset without scheduling it', async ({player}) => {
  await ready();
  await player.makeOp();
  const dialogs = watchApocalypseDialogs(player);
  const config = new URL('../../../build/plugwright-host/plugins/ArcEvents/apocalypse.yml', import.meta.url);
  const original = await readFile(config, 'utf8');
  async function next(action, id) {
    const since = dialogs.screens.length;
    action();
    return until(() => dialogs.screens.slice(since).findLast(screen => apocButton(screen, id)),
      `Admin dialog did not expose ${id}`);
  }
  try {
    const expedition = await next(() => player.chat('/events admin apocalypse'), 'reset');
    const form = await next(() => apocClick(player, expedition, 'reset'), 'preview');
    const field = form.inputs?.find(input => input.key === 'value');
    assert.match(field?.initial ?? '', /^arcevents_apocalypse_[0-9_]+$/);
    const target = 'arcevents_admin_dialog_smoke';
    const id = apocButton(form, 'preview').action.id;
    const client = player.bot._client;
    // The fixture serializer encodes optional NBT with a boolean. Paper uses a byte count.
    // Keep its packet ID and resource key, then append the real native form response.
    const withoutInput = client.serializer.createPacketBuffer({name: 'custom_click_action', params: {id}});
    assert.equal(withoutInput.at(-1), 0);
    const data = nbt.proto.createPacketBuffer('anonymousNbt', {type: 'compound', value: {
      [field.key]: {type: 'string', value: target},
    }});
    assert.ok(data.length > 0 && data.length < 128);
    const preview = await next(() => client.writeRaw(Buffer.concat([
      withoutInput.subarray(0, -1), Buffer.from([data.length]), data,
    ])), 'queue_reset');
    assert.ok(JSON.stringify(preview.body).includes(target));
    assert.ok(!apocButton(form, 'queue_reset'), 'The unchecked form offered a world reset');
    const edited = await next(() => apocClick(player, preview, 'edit'), 'preview');
    assert.equal(edited.inputs.find(input => input.key === field.key)?.initial, target);
    assert.equal(await readFile(config, 'utf8'), original, 'Preview or editing scheduled a reset');
  } finally {
    dialogs.stop();
  }
});
async function sourceMarkers(admin,kind) {
  const since=admin.getMessageBufferIndex();admin.chat(`/arcevents apocalypse markers ${kind}`);
  await expect(admin).toHaveReceivedMessage(/^ARCEVENTS_APOCALYPSE_MARKER /,{since,timeout:20000});
  await pause(150);
  return admin.messageBuffer.slice(since).filter(x=>x.startsWith('ARCEVENTS_APOCALYPSE_MARKER ')).map(line=>{
    const values=Object.fromEntries([...line.matchAll(/ ([a-z_]+)=(\S+)/g)].map(([,k,v])=>[k,v]));
    return {...values,x:Number(values.x),y:Number(values.y),z:Number(values.z)};
  });
}
async function sourceContainer(admin,player,marker) {
  await teleport(admin,player,marker.x+.5,marker.y+1,marker.z+.5);
  const at=new Vec3(marker.x,marker.y,marker.z);
  await until(()=>['chest','barrel','trapped_chest'].includes(player.bot.blockAt(at)?.name),'Source loot container block did not arrive');
  return openAfterSourceCheckpoint(player,player.bot.blockAt(at));
}
async function openAfterSourceCheckpoint(player,block) {
  const {bot}=player;
  let since=player.getMessageBufferIndex();
  // Keep one native window listener and its timeout across explicit server requests to wait.
  const opening=bot.openContainer(block);
  while(true) {
    const window=await Promise.race([opening,pause(250)]);
    if(window)return window;
    // Match the English apocalypse.pending response, never a chat message containing it.
    if(!bot.currentWindow&&player.messageBuffer.slice(since).includes('Please wait a moment.')) {
      since=player.getMessageBufferIndex();
      console.log('[Apocalypse native] Retrying source chest after pending checkpoint');
      await bot.activateBlock(block);
    }
  }
}
async function withdrawSourceStack(player,container) {
  const item=container.containerItems().find(item=>nativePdc([item.components,item.nbt],'arcevents:apocalypse_source_item'));
  assert.ok(item,'Source component crate contained no identified source material');
  return moveSourceStack(player,container,item);
}
async function moveSourceStack(player,container,item) {
  await player.bot._syncWindow(container);
  assert.equal(container.selectedItem,null,'Source container transfer started with a non-empty native cursor');
  const sourceSlot=item.slot;
  const one=container.slots[sourceSlot];
  assert.deepEqual(itemState(one),itemState(item),'The selected source stack changed before transfer');
  const identity=JSON.stringify({...itemState(one),count:0}),amount=one.count;
  // The server syncs an open container's player slots before Mineflayer copies them back to window 0 on close.
  const count=()=>container.slots.slice(container.inventoryStart,container.inventoryEnd)
    .filter(item=>item&&JSON.stringify({...itemState(item),count:0})===identity)
    .reduce((total,item)=>total+item.count,0);
  const before=count(),expected=container.slots.slice(0,container.inventoryStart).map(itemState);
  expected[sourceSlot]=null;
  const remaining=JSON.stringify(expected);
  const destination=container.firstEmptySlotRange(container.hotbarStart,container.inventoryEnd);
  assert.notEqual(destination,null,'Source container fixture requires one empty hotbar slot');
  // Type-only withdraw can merge different component-backed items. A native empty-slot swap preserves identity.
  await player.bot.clickWindow(sourceSlot,destination-container.hotbarStart,2);
  await player.bot._syncWindow(container);
  // An earlier full-window reply can arrive first when taking two stacks from the same chest.
  await until(()=>container.slots[sourceSlot]===null && container.slots[destination]!==null,
    'Paper did not confirm the source slot emptied into the selected hotbar slot',5000);
  assert.deepEqual(itemState(container.slots[destination]),itemState(item),'The destination stack differs from the selected source');
  assert.equal(count(),before+amount,'Native source stack transfer changed its identity or quantity');
  assert.equal(container.selectedItem,null,'Native source stack transfer left items on the cursor');
  assert.equal(JSON.stringify(container.slots.slice(0,container.inventoryStart).map(itemState)),remaining,
    'Native source stack transfer changed unrelated container contents');
  return remaining;
}

test('Apocalypse enters through the native menu and opens actionable guide routes without granting items',async({player,createPlayer})=>{
  await ready();const admin=await createPlayer({username:`GuideQA${Math.floor(Math.random()*100000)}`});await admin.makeOp();
  const origin=items(player),dialogs=watchApocalypseDialogs(player);
  try {
    player.chat('/arcevents');
    const menu=await until(()=>dialogs.screens.find(s=>apocButton(s,'action_apocalypse_menu_name')),'Apocalypse entry missing from native main menu');
    const cardSince=dialogs.screens.length;
    apocClick(player,menu,'action_apocalypse_menu_name');
    const enter='action_apocalypse_campaign_common_name';
    let card=await until(()=>dialogs.screens.slice(cardSince).find(s=>apocButton(s,enter)),'Apocalypse card did not offer ordinary entry');
    const friends='action_apocalypse_campaign_friend_name';
    assert.ok(apocButton(card,'action_apocalypse_campaign_own_name')&&apocButton(card,friends),
      'The ordinary player cannot choose their own or a friend’s expedition');
    assert.ok(!apocButton(card,'action_menu_event_admin_panel_name'),'The ordinary player received the admin panel');
    const friendSince=dialogs.screens.length, initialClears=dialogs.clears;
    apocClick(player,card,friends);
    const form=await until(()=>dialogs.screens.slice(friendSince).find(s=>apocButton(s,'join')),'No named friend entry form');
    const ownerField=form.inputs?.find(input=>input.key==='player');
    assert.ok(ownerField,'The friend form has no owner name field');
    assert.match(JSON.stringify(ownerField.label),/Owner/i);
    const back=apocButtons(form).find(button=>button.action.id.includes('/arc_history_exit_'));
    assert.ok(back,'The friend form has no history footer');
    const returnSince=dialogs.screens.length;
    apocClick(player,form,back.action.id.split('/').at(-1));
    card=await until(()=>dialogs.screens.slice(returnSince).find(s=>apocButton(s,enter)),'Back did not restore the Apocalypse card');
    assert.equal(dialogs.clears,initialClears,'Opening or leaving the friend form closed the dialog');
    apocClick(player,card,enter);await players(admin,1);
    const expedition=items(player);
    const screenAfter=async(action, predicate, message)=>{
      const since=dialogs.screens.length;
      action();
      return until(()=>dialogs.screens.slice(since).find(predicate),message);
    };
    const openChapter=(screen,id,expected)=>screenAfter(()=>apocClick(player,screen,id),
      s=>apocButton(s,expected),`The ${id} action did not open ${expected}`);
    const isJournal=s=>apocButton(s,'map')&&apocButton(s,'equipment')&&apocButton(s,'hazards')&&apocButton(s,'leave');
    const guide=await screenAfter(()=>player.chat('/arcevents'),isJournal,'Bare /arcevents did not open the journal');
    assert.match(JSON.stringify(guide.title),/Field journal/);
    assert.ok(!apocButton(guide,'track_supplies')&&!apocButton(guide,'refresh'));
    const clearBeforePages=dialogs.clears;
    let map=await openChapter(guide,'map','place_supplies');
    assert.ok(apocButton(map,'place_exit'),'The map is missing the surface exit');
    assert.ok(apocButton(map,'place_weapons')||apocButton(map,'place_city'),'The map has no real surface destination');
    for(let cycle=0;cycle<3;cycle++){
      const place=await openChapter(map,'place_supplies','track_supplies');
      assert.match(JSON.stringify(place.title),/Bunker supply room/);
      map=await openChapter(place,'back','place_supplies');
    }
    const place=await openChapter(map,'place_supplies','track_supplies');
    assert.equal(dialogs.clears,clearBeforePages,'Native map navigation closed the journal between pages');
    const trackSince=player.getMessageBufferIndex();
    apocClick(player,place,'track_supplies');
    await expect(player).toHaveReceivedMessage(/^Marked on your map — Bunker supply room\.\n[^\n]+\n\s*X -?\d+ · Y -?\d+ · Z -?\d+$/,{since:trackSince});
    // The selected target reserves 12 of 73 cells in ARC's text fallback, except occupied ones.
    const strip=/^<[ NSEW◇↑↓←→]{61,63}>$/u;
    const bars=()=>player.bot.bossBars.filter(bar=>strip.test(String(bar.title)));
    const compass=await until(()=>bars().find(bar=>/[◇↑↓]/u.test(String(bar.title))),'The compass did not mark the supply room ahead');
    const direction=()=>String(bars().find(bar=>bar.entityUUID===compass.entityUUID)?.title);
    const yaw=player.bot.entity.yaw;
    await player.bot.look(yaw+Math.PI/2,0,true);
    await until(()=>direction().endsWith('→>'),'Turning left did not point back to the supply room on the right');
    await player.bot.look(yaw,0,true);
    await until(()=>/[◇↑↓]/u.test(direction()),'Turning back did not restore the supply room mark');
    assert.equal(bars().length,1,'Tracking opened duplicate compass bars');
    assert.equal(items(player),expedition,'Reading and marking a place changed expedition items');
    let fresh=await screenAfter(()=>player.chat('/arcevents apocalypse guide'),isJournal,'The journal command did not reopen its cover');
    const marked=await openChapter(fresh,'map','place_supplies');
    assert.match(JSON.stringify(apocButton(marked,'place_supplies').label),/✔/);
    fresh=await openChapter(marked,'back','equipment');
    const equipment=await openChapter(fresh,'equipment','back');
    for(const topic of [/crowbar/i,/Durin/,/ammo/i,/reload/i]) assert.match(JSON.stringify(equipment.body),topic);
    fresh=await openChapter(equipment,'back','hazards');
    const hazards=await openChapter(fresh,'hazards','back');
    for(const topic of [/vaccine/i,/horde/i]) assert.match(JSON.stringify(hazards.body),topic);
    const returned=await openChapter(hazards,'back','leave');
    apocClick(player,returned,'leave');
    await players(admin,0);
    await until(()=>!player.bot.bossBars.some(bar=>bar.entityUUID===compass.entityUUID),'The expedition compass survived departure');
    await until(()=>items(player)===origin,'Journal departure did not restore the original inventory');
  }finally{dialogs.stop();player.chat('/arcevents leave');admin.bot.quit();}
});

test('Shift+F opens Apocalypse administration from the field journal only for staff', async ({player, createPlayer}) => {
  await ready();
  const observer = await createPlayer({username: `JournalQA${Math.floor(Math.random() * 100000)}`});
  await observer.makeOp();
  const origin = items(player);
  const dialogs = watchApocalypseDialogs(player);
  const journal = screen => apocButton(screen, 'equipment') && apocButton(screen, 'leave');
  const next = async (action, predicate, message) => {
    const since = dialogs.screens.length;
    await action();
    return until(() => dialogs.screens.slice(since).find(predicate), message);
  };
  try {
    player.chat('/arcevents apocalypse');
    await players(observer, 1);
    const guest = await next(() => shiftSwap(player), journal, 'Shift+F did not open the field journal for the participant');
    assert.match(JSON.stringify(guest.title), /Field journal/);
    assert.ok(!apocButton(guest, 'admin'), 'An ordinary player saw the administration entry');
    const guestClears = dialogs.clears;
    apocClick(player, guest, 'close');
    await until(() => dialogs.clears > guestClears, 'The field journal did not close');

    await player.makeOp();
    const staff = await next(() => shiftSwap(player), journal, 'Shift+F did not reopen the field journal for the administrator');
    assert.match(JSON.stringify(apocButton(staff, 'admin')?.label), /Admin panel/);
    const staffClears = dialogs.clears;
    const panel = await next(() => apocClick(player, staff, 'admin'),
      screen => ['reset', 'day', 'supplies'].every(id => apocButton(screen, id)),
      'The journal did not open the Apocalypse administration panel');
    assert.ok(!apocButton(panel, 'matches'), 'The journal opened a shared administration panel');
    const back = screen => {
      const button = apocButtons(screen).find(button => JSON.stringify(button.label).includes('gui.back'));
      assert.ok(button, 'The admin screen did not offer Back');
      return button.action.id.split('/').at(-1);
    };
    const supplyMenu = screen => ['pistol', 'ammo', 'medical'].every(id => apocButton(screen, id));
    const supplies = await next(() => apocClick(player, panel, 'supplies'), supplyMenu, 'Missing grant actions');
    const afterPistol = await next(() => apocClick(player, supplies, 'pistol'), supplyMenu, 'Pistol grant did not return to the grant menu');
    await until(() => player.bot.inventory.items().some(item =>
      nativePdc([item.components, item.nbt], 'arcevents:world_firearm') === 'FIVE_SEVEN'), 'No actual pistol was granted');
    const afterAmmo = await next(() => apocClick(player, afterPistol, 'ammo'), supplyMenu, 'Ammo grant did not return to the grant menu');
    await until(() => player.bot.inventory.items().some(item => item.count === 24 &&
      nativePdc([item.components, item.nbt], 'arcevents:world_ammunition') !== undefined), 'No actual ammunition was granted');
    const backPanel = await next(() => apocClick(player, afterAmmo, back(afterAmmo)), screen => apocButton(screen, 'reset'),
      'Back from supply grants did not restore the Apocalypse panel');
    const restored = await next(() => apocClick(player, backPanel, back(backPanel)), journal,
      'Back from Apocalypse administration did not restore the field journal');
    assert.ok(apocButton(restored, 'admin'));
    assert.equal(dialogs.clears, staffClears, 'Moving between the journal and administration interrupted the native flow');
    apocClick(player, restored, 'leave');
    await players(observer, 0);
    await until(() => items(player) === origin, 'Admin grant items escaped to the original inventory');
  } finally {
    dialogs.stop();
    player.chat('/arcevents leave');
    observer.bot.quit();
  }
});

test('Apocalypse ordinary city chest stocks a pistol with usable rounds only once', async ({player, createPlayer}) => {
  await ready();
  const admin = await createPlayer({username: `CityStockQA${Math.floor(Math.random() * 100000)}`});
  await admin.makeOp();
  const origin = items(player);
  const pdc = (item, name) => nativePdc([item?.components, item?.nbt], `arcevents:${name}`);
  try {
    player.chat('/arcevents apocalypse');
    await players(admin, 1);
    admin.chat(`/effect give ${player.username} minecraft:resistance 30 255 true`);
    // Source waterfront kitchen, seed 68200133: this chest rolls the supplemental cache.
    const at = new Vec3(-110, 78, -6);
    await teleport(admin, player, at.x + .5, at.y + 1, at.z + .5);
    const block = await until(() => {
      const current = player.bot.blockAt(at);
      return current?.name === 'chest' && current;
    }, 'The source city kitchen chest did not load');
    const chest = await openAfterSourceCheckpoint(player, block);
    const gun = chest.containerItems().find(item => pdc(item, 'world_firearm') === 'FIVE_SEVEN');
    const ammo = chest.containerItems().find(item => pdc(item, 'world_ammunition') !== undefined);
    assert.ok(gun && ammo, 'The city chest did not contain the paired gun and ammo');
    assert.equal(pdc(gun, 'world_loaded_rounds'), 0);
    for (const type of ['attack_animation', 'interact_animation']) {
      assert.deepEqual(gun.components.find(component => component.type === type)?.data, { type: 'none', duration: 6 }, type);
    }
    assert.equal(ammo.count, 24);
    assert.ok(chest.containerItems().some(item => item.name === 'bread'), 'The original chest contents disappeared');
    await moveSourceStack(player, chest, gun);
    await moveSourceStack(player, chest, ammo);
    chest.close();
    await pause(150);
    const reopened = await player.bot.openContainer(block);
    assert.ok(!reopened.containerItems().some(item => pdc(item, 'world_firearm') || pdc(item, 'world_ammunition') !== undefined),
      'Opening the city chest again reissued the cache');
    reopened.close();
    await player.bot.equip(player.bot.inventory.items().find(item => pdc(item, 'world_firearm') === 'FIVE_SEVEN'), 'hand');
    swapHands(player);
    await until(() => Number(pdc(player.bot.heldItem, 'world_loaded_rounds')) > 0, 'The found rounds did not reload the pistol', 12000);
    player.chat('/arcevents leave');
    await players(admin, 0);
    await until(() => items(player) === origin, 'City chest loot escaped to the original inventory');
  } finally {
    player.chat('/arcevents leave');
    admin.bot.quit();
  }
});

test('Apocalypse original armories and ammo supply usable native firearms and crowbar crates stay finite',async({player,createPlayer})=>{
  await ready();const admin=await createPlayer({username:`LootQA${Math.floor(Math.random()*100000)}`});await admin.makeOp();
  const origin=items(player);
  try {
    player.chat('/arcevents apocalypse');await players(admin,1);
    // Actor-only setup isolates supply interaction from the already-advanced world's hostile pressure.
    admin.chat(`/gamemode creative ${player.username}`);await pause(300);
    const armed=await sourceMarkers(admin,'WEAPONS');let found=null;
    for(const marker of armed) {
      const chest=await sourceContainer(admin,player,marker);
      const gun=chest.containerItems().find(i=>/world_firearm/.test(JSON.stringify(i.components??i.nbt)));
      if(gun){await chest.withdraw(gun.type,null,1);found=marker;chest.close();break;}
      chest.close();
    }
    assert.ok(found,'No firearm in the deterministic bounded sample of source armories');
    const ammunition=await sourceMarkers(admin,'AMMO');let received=false;
    for(const marker of ammunition) {
      const chest=await sourceContainer(admin,player,marker);
      const ammo=chest.containerItems().find(i=>/world_ammunition/.test(JSON.stringify(i.components??i.nbt))||i.name==='iron_nugget');
      if(ammo){await chest.withdraw(ammo.type,null,Math.min(ammo.count,32));received=true;chest.close();break;}
      chest.close();
    }
    assert.ok(received,'Source ammo containers supplied no usable rounds');
    const gun=player.bot.inventory.items().find(i=>/world_firearm/.test(JSON.stringify(i.components??i.nbt)));
    assert.ok(gun);await player.bot.equip(gun,'hand');
    const loaded=()=>nativePdc(player.bot.heldItem?.components??player.bot.heldItem?.nbt,'arcevents:world_loaded_rounds');
    assert.equal(loaded(),0,'Original unloaded gun was given a free native magazine');
    admin.chat(`/effect give ${player.username} minecraft:resistance 30 255 true`);await pause(200);
    admin.chat(`/gamemode survival ${player.username}`);await pause(200);
    swapHands(player);
    await until(()=>Number(loaded())>0,'Source firearm did not reload with source ammo',12000);
    const beforeShot=Number(loaded());
    admin.chat(`/execute at ${player.username} run summon minecraft:zombie ~2 ~ ~ {NoAI:1b,Tags:["apoc_gun_qa"]}`);
    await pause(300);
    const enemy=player.bot.nearestEntity(e=>e.name==='zombie');assert.ok(enemy,'Native firearm target missing');
    await player.bot.lookAt(enemy.position.offset(0,1.5,0),true);player.bot.attack(enemy);
    await until(()=>Number(loaded())===beforeShot-1,'Accepted native shot did not consume its source-loaded round');
    admin.chat('/execute in minecraft:arcevents_apocalypse_v2 run kill @e[tag=apoc_gun_qa]');
    admin.chat(`/gamemode creative ${player.username}`);await pause(200);
    const crate=(await sourceMarkers(admin,'CRATES'))[0];assert.ok(crate);
    await teleport(admin,player,crate.x+.5,crate.y+1,crate.z+.5);
    const at=new Vec3(crate.x,crate.y,crate.z);
    await until(()=>player.bot.blockAt(at)?.name==='barrel','Source component crate missing');
    admin.chat(`/item replace entity ${player.username} weapon.mainhand with minecraft:iron_sword`);await pause(250);
    let since=player.getMessageBufferIndex();await player.bot.activateBlock(player.bot.blockAt(at));
    await expect(player).toHaveReceivedMessage(/crowbar/i,{since,timeout:6000});
    admin.chat(`/item replace entity ${player.username} weapon.mainhand with minecraft:iron_sword[custom_data={PublicBukkitValues:{"arcevents:apocalypse_tool":"CROWBAR"}}]`);await pause(250);
    const parts=await player.bot.openContainer(player.bot.blockAt(at));assert.ok(parts.containerItems().length>0,'A source crowbar did not open the materials crate');
    const expected=await withdrawSourceStack(player,parts);parts.close();
    const fresh=await player.bot.openContainer(player.bot.blockAt(at));await player.bot._syncWindow(fresh);
    const remaining=JSON.stringify(fresh.slots.slice(0,fresh.inventoryStart).map(itemState));
    assert.equal(remaining,expected,'The first native reopen changed the confirmed source crate withdrawal');fresh.close();
    const again=await player.bot.openContainer(player.bot.blockAt(at));
    await player.bot._syncWindow(again);
    assert.equal(JSON.stringify(again.slots.slice(0,again.inventoryStart).map(itemState)),remaining,'Reopening rerolled or refilled a source component crate');again.close();
    player.chat('/arcevents leave');await players(admin,0);await until(()=>items(player)===origin,'Source armory/crate flow changed origin items');
  }finally{player.chat('/arcevents leave');admin.bot.quit();}
});

test('Apocalypse admits source loot from a player-added west double-chest half and preserves both halves',async({player,createPlayer})=>{
  await ready();const admin=await createPlayer({username:`DoubleQA${Math.floor(Math.random()*100000)}`});await admin.makeOp();const origin=items(player);
  try {
    player.chat('/arcevents apocalypse');await players(admin,1);
    admin.chat(`/gamemode creative ${player.username}`);await pause(200);
    // The firearm case claims index3; use a distinct deterministic rifle container.
    const marker=(await sourceMarkers(admin,'WEAPONS'))[4];assert.ok(marker);
    await teleport(admin,player,marker.x+.5,marker.y+1,marker.z+.5);
    const run=async command=>{const since=admin.getMessageBufferIndex();admin.chat(`/execute in minecraft:arcevents_apocalypse_v2 run ${command}`);await expect(admin).toHaveReceivedMessage(/Changed the block|Modified block data/,{since,timeout:10000});};
    await run(`setblock ${marker.x} ${marker.y} ${marker.z} minecraft:air`);
    await run(`setblock ${marker.x-1} ${marker.y} ${marker.z} minecraft:air`);
    await run(`setblock ${marker.x} ${marker.y} ${marker.z} minecraft:chest[facing=north,type=right]`);
    await run(`setblock ${marker.x-1} ${marker.y} ${marker.z} minecraft:chest[facing=north,type=left]`);
    await run(`data merge block ${marker.x-1} ${marker.y} ${marker.z} {Items:[{Slot:26b,id:"minecraft:diamond",count:2}]}`);
    await pause(250);
    const added=new Vec3(marker.x-1,marker.y,marker.z);
    await until(()=>player.bot.blockAt(added)?.name==='chest','Player-added half did not arrive in native chunk packets',30000);
    const box=await openAfterSourceCheckpoint(player,player.bot.blockAt(added));
    assert.equal(box.inventoryStart,54,'Native fixture did not form a double chest');
    assert.ok(box.containerItems().some(i=>i.name==='diamond'&&i.count===2),'Source admission overwrote the player half');
    const claimed=admin.getMessageBufferIndex();
    admin.chat(`/execute in minecraft:arcevents_apocalypse_v2 run data get block ${marker.x} ${marker.y} ${marker.z} PublicBukkitValues."arcevents:apocalypse_original_loot_v1"`);
    await expect(admin).toHaveReceivedMessage(/1b/,{since:claimed,timeout:10000});
    assert.ok(box.containerItems().some(i=>/world_firearm/.test(JSON.stringify(i.components??i.nbt))),'Opening the unmarked west half bypassed source stocking');
    const remaining=JSON.stringify(box.slots.slice(0,box.inventoryStart).map(itemState));box.close();await pause(100);
    const again=await player.bot.openContainer(player.bot.blockAt(added));assert.equal(JSON.stringify(again.slots.slice(0,again.inventoryStart).map(itemState)),remaining);again.close();
    player.chat('/arcevents leave');await players(admin,0);await until(()=>items(player)===origin,'Double-chest flow changed origin inventory');
  }finally{player.chat('/arcevents leave');admin.bot.quit();}
});

test('Apocalypse starter barrel hints follow shared stock and stay quiet on reopen', async ({player, createPlayer}) => {
  await ready();
  const admin = await createPlayer({username: `SupplyQA${Math.floor(Math.random() * 100000)}`});
  const peer = await createPlayer({username: `SupplyPeer${Math.floor(Math.random() * 100000)}`});
  await admin.makeOp();
  const storage = `arcevents:${admin.username.toLowerCase()}`;
  const routeNotice = /^Marked on your map — /;
  const client = player.bot._client;
  const sparkles = new Set();
  const markers = (await sourceMarkers(admin, 'LOOT')).filter(marker =>
    marker.source_block === 'lootr:lootr_barrel' && marker.loot_table.endsWith('/supplychest'));
  assert.equal(markers.length, 2);
  const {spawn_x, spawn_z} = await qa(admin);
  const fromSpawn = marker => Math.hypot(marker.x - Number(spawn_x), marker.z - Number(spawn_z));
  const [drained, stocked] = markers.sort((a, b) => fromSpawn(a) - fromSpawn(b));
  const block = `${drained.x} ${drained.y} ${drained.z}`;
  const position = new Vec3(drained.x, drained.y, drained.z);
  const observe = packet => {
    if (packet.particle?.type !== 'wax_on') return;
    for (const marker of markers) {
      const distance = Math.hypot(packet.x - marker.x - .5, packet.z - marker.z - .5);
      if (Math.abs(distance - .58) < .01 && Math.abs(packet.y - marker.y - .88) < .01) sparkles.add(marker);
    }
  };
  async function editData(command) {
    const since = admin.getMessageBufferIndex();
    admin.chat(`/execute in minecraft:arcevents_apocalypse_v2 run ${command}`);
    await expect(admin).toHaveReceivedMessage(/Modified (block data|storage)/, {since, timeout: 10000});
  }
  let backedUp = false;
  client.on('world_particles', observe);
  try {
    peer.chat('/arcevents apocalypse');
    await players(admin, 1);
    const supply = await sourceContainer(admin, peer, drained);
    await peer.bot._syncWindow(supply);
    assert.ok(supply.containerItems().length > 0, 'The source starter batch did not reach the barrel');
    supply.close();
    await editData(`data modify storage ${storage} items set from block ${block} Items`);
    backedUp = true;
    await editData(`data remove block ${block} Items`);

    const entry = player.getMessageBufferIndex();
    player.chat('/arcevents apocalypse');
    await players(admin, 2);
    await until(() => player.messageBuffer.slice(entry).some(line => routeNotice.test(line) &&
      line.includes(`X ${stocked.x} · Y ${stocked.y} · Z ${stocked.z}`)), 'The new survivor was directed to the drained starter barrel');
    await teleport(admin, player, drained.x + .5, drained.y + 1, drained.z + .5);
    await until(() => sparkles.has(stocked), 'The available starter barrel produced no native particle packet');

    const repeated = peer.getMessageBufferIndex();
    for (let i = 0; i < 2; i++) {
      const reopened = await peer.bot.openContainer(peer.bot.blockAt(position));
      await peer.bot._syncWindow(reopened);
      assert.equal(reopened.containerItems().length, 0, 'Reopening refilled the drained shared barrel');
      reopened.close();
      await pause(1500);
    }
    assert.ok(!sparkles.has(drained), 'A survivor who had not visited the empty barrel received its supply particles');
    assert.ok(!peer.messageBuffer.slice(repeated).some(line => routeNotice.test(line)), 'Reopening the same starter barrel repeated a guide route notice');
  } finally {
    client.off('world_particles', observe);
    try {
      if (backedUp) {
        await editData(`data modify block ${block} Items set from storage ${storage} items`);
        await editData(`data remove storage ${storage} items`);
      }
    } finally {
      player.chat('/arcevents leave');
      peer.chat('/arcevents leave');
      peer.bot.quit();
      admin.bot.quit();
    }
  }
});
