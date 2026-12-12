package ru.ruscrafting.events.paper

import com.sk89q.worldedit.internal.util.VarIntIterator
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import org.bukkit.World
import org.enginehub.linbus.stream.LinBinaryIO
import org.enginehub.linbus.tree.LinRootEntry
import org.enginehub.linbus.tree.LinTagType
import ru.ruscrafting.events.domain.BreachSite
import java.io.DataInputStream
import java.util.zip.GZIPInputStream
import kotlin.math.floor
import kotlin.math.hypot

class BreachArenaTest : StringSpec({
    "ten clear starts face opposite sides of the central log screen and both full sites have level footing" {
        val world = mockk<World>()
        val block = deadwoodBlocks()
        val ground = setOf("red_sand", "red_sandstone", "orange_terracotta", "dirt")
        fun checkClear(x: Int, y: Int, z: Int) {
            (block(x, y - 1, z) in ground) shouldBe true
            block(x, y, z) shouldBe "air"
            block(x, y + 1, z) shouldBe "air"
        }

        val starts = listOf(true, false).flatMap { attacking ->
            List(5) { BreachArena.spawn(world, attacking, it) }.onEach { start ->
                checkClear(start.blockX, start.blockY, start.blockZ)
                BreachArena.siteAt(start) shouldBe null
                start.blockY shouldBe 68
                (start.blockX in (if (attacking) 80..81 else 16..17)) shouldBe true
                (start.blockZ in 41..45) shouldBe true
                start.yaw shouldBe if (attacking) 90f else -90f
            }
        }
        starts.distinctBy { it.blockX to it.blockZ }.size shouldBe 10
        // Every eye-to-eye segment crosses this entire span of solid wood at Y=69.
        for (z in 41..45) block(47, 69, z) shouldBe "spruce_log"

        val radius = BreachArena.RADIUS
        BreachSite.entries.forEach { site ->
            val center = BreachArena.center(world, site)
            fun cells(axis: Double) = floor(axis - radius).toInt()..floor(axis + radius).toInt()
            for (x in cells(center.x)) for (z in cells(center.z)) {
                val dx = center.x - center.x.coerceIn(x.toDouble(), x + 1.0)
                val dz = center.z - center.z.coerceIn(z.toDouble(), z + 1.0)
                if (hypot(dx, dz) <= radius) checkClear(x, center.blockY, z)
            }
        }
    }

    "a hold includes the ring but cannot continue beyond it or on another level" {
        val world = mockk<World>()
        val radius = BreachArena.RADIUS
        BreachSite.entries.forEach { site ->
            val center = BreachArena.center(world, site)
            BreachArena.siteAt(center) shouldBe site
            BreachArena.siteAt(center.clone().add(radius, 0.0, 0.0)) shouldBe site
            BreachArena.siteAt(center.clone().add(0.0, 0.0, -radius - 0.01)) shouldBe null
            BreachArena.siteAt(center.clone().add(radius, 0.0, radius)) shouldBe null
            BreachArena.siteAt(center.clone().add(0.0, 1.0, 0.0)) shouldBe null
            BreachArena.siteAt(center.clone().add(0.0, -1.0, 0.0)) shouldBe null
        }
    }
})

/** Sponge v2 stores x fastest, then z, then y. ArenaWorldProvisioner pastes the minimum at Y=64. */
private fun deadwoodBlocks(): (Int, Int, Int) -> String {
    val template = requireNotNull(PackagedArenaTemplates.find("deadwood-v1"))
    val stream = requireNotNull(BreachArenaTest::class.java.classLoader.getResourceAsStream(template.files.single().resource))
    val root = DataInputStream(GZIPInputStream(stream)).use { LinRootEntry.readFrom(LinBinaryIO.read(it)).value() }
    val palette = root.getTag("Palette", LinTagType.compoundTag()).value().entries.associate { (state, tag) ->
        LinTagType.intTag().cast(tag).value() to state.removePrefix("minecraft:").substringBefore('[')
    }
    val ids = VarIntIterator(root.getTag("BlockData", LinTagType.byteArrayTag()).value())
    val blocks = Array(template.width * template.length * template.height) { palette.getValue(ids.nextInt()) }
    return { x, y, z -> blocks[((y - 64) * template.length + z) * template.width + x] }
}
