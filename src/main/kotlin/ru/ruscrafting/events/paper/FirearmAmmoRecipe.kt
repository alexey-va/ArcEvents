package ru.ruscrafting.events.paper

import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.inventory.PrepareAnvilEvent
import org.bukkit.event.inventory.PrepareGrindstoneEvent
import org.bukkit.event.inventory.PrepareItemCraftEvent
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.RecipeChoice
import org.bukkit.inventory.ShapelessRecipe
import org.bukkit.plugin.Plugin

/** One nugget of iron per charge. Exact choices keep custom ingredients out of the recipes. */
internal class FirearmAmmoRecipe(private val plugin: Plugin, private val firearms: TttFirearms) : Listener, AutoCloseable {
    internal val recipes = AmmoBox.entries.map { box ->
        val key = NamespacedKey(plugin, "ammo_box_${box.key}")
        ShapelessRecipe(key, firearms.ammoBox(null, box)).apply {
            repeat(box.capacity / 9) { addIngredient(RecipeChoice.ExactChoice(ItemStack.of(Material.IRON_INGOT))) }
            repeat(box.capacity % 9) { addIngredient(RecipeChoice.ExactChoice(ItemStack.of(Material.IRON_NUGGET))) }
        }
    }

    init {
        val installed = mutableListOf<NamespacedKey>()
        try {
            for (recipe in recipes) {
                check(plugin.server.addRecipe(recipe)) { "Could not register ammunition recipe: ${recipe.key}" }
                installed.add(recipe.key)
            }
            plugin.server.onlinePlayers.forEach { it.discoverRecipes(installed) }
        } catch (failure: Exception) {
            installed.forEach { plugin.server.removeRecipe(it) }
            throw failure
        }
    }

    @EventHandler
    fun onJoin(event: PlayerJoinEvent) { recipes.forEach { event.player.discoverRecipe(it.key) } }

    // Open boxes have a vanilla damage bar, but only reloading may change their contents.
    private fun isBox(item: ItemStack?) = item != null && item.type == Material.PAPER &&
        item.persistentDataContainer.has(firearms.boxKey)

    @EventHandler
    fun craft(event: PrepareItemCraftEvent) {
        if (event.inventory.matrix.any(::isBox)) event.inventory.result = null
    }

    @EventHandler
    fun grind(event: PrepareGrindstoneEvent) {
        if (isBox(event.inventory.getItem(0)) || isBox(event.inventory.getItem(1))) event.result = null
    }

    @EventHandler
    fun repair(event: PrepareAnvilEvent) {
        if (isBox(event.inventory.getItem(0)) || isBox(event.inventory.getItem(1))) event.result = null
    }

    override fun close() { recipes.forEach { plugin.server.removeRecipe(it.key) } }
}
