package ru.ruscrafting.events.paper

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import net.kyori.adventure.text.Component
import kotlin.math.tan

class EventActionHudTest : StringSpec({
    "two-line ammunition stays below the wave counter and above the sights at narrow FOV" {
        val text = Component.text("8/48  144\nFire  Aim")
        val magazine = eventActionHudBounds(text, ammunition = true)
        val hint = eventActionHudBounds(text)
        val height = 240.0 // Smallest logical GUI height. The wave occupies rows 3 through 12.
        for (zoom in listOf(1f, 1.15f, 1.35f, 3f, 5f)) {
            val pose = eventActionHudPose(magazine, zoom)
            pose.scale shouldBe eventActionHudPose(hint, zoom).scale
            for (fov in 55..70) {
                val projection = height / (2 * tan(Math.toRadians(fov * .5 / zoom)) * pose.forward)
                val center = height / 2 + pose.down * projection
                val radius = magazine.verticalRadius * pose.scale * projection
                (center - radius >= 15) shouldBe true
                (center + radius < height / 4) shouldBe true
            }
        }
        eventActionHudPose(hint).down shouldBe -1.30
    }
})
