package ru.ruscrafting.events.paper

import com.github.retrooper.packetevents.PacketEvents
import com.github.retrooper.packetevents.PacketEventsAPI
import com.github.retrooper.packetevents.manager.server.ServerManager
import com.github.retrooper.packetevents.manager.server.ServerVersion
import com.github.retrooper.packetevents.wrapper.PacketWrapper
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerClearTitles
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSetTitleText
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSetTitleTimes
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.TextComponent
import net.kyori.adventure.text.format.ShadowColor
import net.kyori.adventure.text.format.TextDecoration

class FirearmHitMarkersTest : StringSpec({
    "four ticks in screen space, refreshed by the latest hit only, with no subtitle or shadow" {
        withTitles {
            val first = hit()
            val second = hit(critical = true)
            val third = hit(critical = true, lethal = true)
            slot.expire(first)
            slot.expire(second)
            packets.size shouldBe 4
            times(0) shouldBe listOf(0, 3, 1)
            for ((index, glyph) in listOf(1 to "×", 2 to "✦", 3 to "✖")) {
                val text = (packets[index] as WrapperPlayServerSetTitleText).title as TextComponent
                text.content() shouldBe glyph
                text.font()?.asString() shouldBe "arc:hit_marker"
                text.shadowColor() shouldBe ShadowColor.none()
                text.color()?.value() shouldBe 0xFFFFFF
                text.decoration(TextDecoration.ITALIC) shouldBe TextDecoration.State.FALSE
                text.decoration(TextDecoration.BOLD) shouldBe TextDecoration.State.FALSE
            }
            slot.expire(third)
            slot.release()
            packets.size shouldBe 6
            (packets[4] as WrapperPlayServerClearTitles).reset shouldBe false
            times(5) shouldBe listOf(10, 70, 20)
        }
    }

    "a high ping extends only the grace after a foreign title and never delays a fresh connection" {
        withTitles {
            slot.expire(hit(pingMillis = 1_000))
            times(0) shouldBe listOf(0, 3, 1)
            slot.times(0, 20, 0)
            slot.title()
            advance(26)
            hit(pingMillis = 1_000)
            packets.size shouldBe 4
            advance(1)
            slot.expire(hit(pingMillis = 1_000))
            times(4) shouldBe listOf(0, 3, 1)
            times(7) shouldBe listOf(0, 20, 0)
        }
    }

    "a title already on screen and a pending subtitle both take priority over hits" {
        withTitles {
            slot.times(2, 20, 3)
            slot.subtitle(Component.text("Next"))
            advance(100)
            hit()
            slot.title()
            advance(24)
            hit()
            slot.subtitle(Component.text("Next"))
            slot.times(-1, 15, -1)
            advance(19)
            hit()
            packets.size shouldBe 0
            advance(4)
            slot.expire(hit())
            times(3) shouldBe listOf(2, 15, 3)
        }
    }

    "a new title, subtitle or timings preempt the glyph and no delayed clear reaches the new owner" {
        for (incoming in listOf("title", "subtitle", "times")) withTitles {
            slot.times(7, 42, 8)
            val token = hit()
            when (incoming) {
                "title" -> slot.title()
                "subtitle" -> slot.subtitle(Component.text("Next"))
                "times" -> slot.times(-1, 61, -1)
            }
            (packets[2] as WrapperPlayServerClearTitles).reset shouldBe false
            times(3) shouldBe listOf(7, 42, 8)
            if (incoming != "title") slot.title()
            slot.expire(token)
            hit()
            slot.release()
            packets.size shouldBe 4
            slot.clear(false)
            slot.expire(hit())
            times(7) shouldBe listOf(7, if (incoming == "times") 61 else 42, 8)
        }
    }

    "a subtitle after the preceding banner ends is protected until a title or an explicit empty subtitle" {
        withTitles {
            slot.title()
            advance(100)
            slot.subtitle(Component.text("Next"))
            advance(3)
            hit()
            packets.size shouldBe 0
            slot.subtitle(Component.empty())
            slot.expire(hit())
            packets.size shouldBe 4
        }
    }

    "reset and cleanup never transfer ownership between connections" {
        withTitles {
            val other = mutableListOf<PacketWrapper<*>>()
            val otherSlot = HitTitleSlot(other::add)
            slot.times(4, 17, 7)
            val old = hit()
            slot.clear(true)
            slot.expire(old)
            packets.size shouldBe 2
            slot.subtitle(Component.text("Next"))
            hit()
            otherSlot.flash(Any(), true)
            otherSlot.release()
            other.size shouldBe 4
            packets.size shouldBe 2
            slot.clear(false)
            hit()
            slot.release()
            times(5) shouldBe listOf(10, 70, 20)
        }
    }
})

private class Titles {
    val packets = mutableListOf<PacketWrapper<*>>()
    private var now = -1_000_000_000L
    val slot = HitTitleSlot(packets::add) { now }

    fun hit(critical: Boolean = false, lethal: Boolean = false, pingMillis: Int = 0) =
        Any().also { slot.flash(it, critical, lethal, pingMillis) }
    fun advance(ticks: Int) { now += ticks * 50_000_000L }
    fun times(index: Int) = (packets[index] as WrapperPlayServerSetTitleTimes).run {
        listOf(fadeInTicks, stayTicks, fadeOutTicks)
    }
}

private fun withTitles(check: Titles.() -> Unit) {
    val previous = PacketEvents.getAPI()
    val api = mockk<PacketEventsAPI<Any>>(relaxed = true)
    every { api.serverManager } returns ServerManager { ServerVersion.V_26_3 }
    try {
        PacketEvents.setAPI(api)
        Titles().check()
    } finally {
        PacketEvents.setAPI(previous)
    }
}
