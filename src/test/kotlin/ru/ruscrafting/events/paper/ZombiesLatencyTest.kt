package ru.ruscrafting.events.paper

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe

class ZombiesLatencyTest : StringSpec({
    "a 253 ms first warning cannot hide the 342 ms peak six seconds later or a second player's spike" {
        val link = ZombiesLink().take(0)
        val first = ZombiesSpikeLog()
        val second = ZombiesSpikeLog()
        first.record(0, 40, 105, link) shouldBe false
        first.record(1_000, 253, 105, link) shouldBe true
        first.record(2_000, 250, 108, link) shouldBe false
        second.record(2_000, 166, 108, link) shouldBe true
        first.record(3_000, 281, 107, link) shouldBe true
        first.record(7_000, 342, 105, link) shouldBe true
        first.record(8_000, 342, 105, link) shouldBe false
        first.record(12_000, 342, 105, link) shouldBe true
        first.record(13_000, 42, 250, link) shouldBe true
    }

    "pair replies by connection and id and preserve timings from the same slowest request" {
        val a = ZombiesLink()
        val b = ZombiesLink()
        a.sent(1000, 1003)
        a.written(1000, 1011)
        b.sent(1000, 1001)
        b.replied(1000, 1031)
        a.sent(1020, 1022)
        a.replied(1020, 1030)
        a.replied(999, 1190)
        a.replied(1000, 1353)
        a.replied(1000, 1900)
        val slow = a.take(2000)
        slow.before shouldBe 3L
        slow.write shouldBe 8L
        slow.reply shouldBe 350L
        slow.pending shouldBe null
        ZombiesSpikeLog().record(0, 80, 105, slow) shouldBe true
        val control = b.take(2000)
        control.reply shouldBe 30L
        control.write shouldBe null
        ZombiesSpikeLog().record(0, 32, 99, control) shouldBe false
        a.take(3000).reply shouldBe null
    }

    "a late reply survives a sampling boundary and foreign clocks do not produce queue estimates" {
        val link = ZombiesLink()
        link.sent(-55555555, 10)
        link.written(-55555555, 30)
        link.outgoing.incrementAndGet()
        link.metadata.incrementAndGet()
        val partial = link.take(300)
        partial.pending shouldBe 290L
        partial.reply shouldBe null
        partial.outbound shouldBe 1
        partial.metadata shouldBe 1
        val log = ZombiesSpikeLog()
        log.record(300, 30, 101, partial) shouldBe true
        link.replied(-55555555, 765)
        val matched = link.take(1000)
        matched.before shouldBe null
        matched.reply shouldBe 755L
        matched.write shouldBe 20L
        matched.pending shouldBe null
        matched.metadata shouldBe 0
        matched.outbound shouldBe 0
        matched.fields().contains("55555555") shouldBe false
        log.record(1000, 30, 105, matched) shouldBe true
        repeat(9) { link.sent(it.toLong(), it.toLong()) }
        link.replied(0, 1000)
        link.take(1000).reply shouldBe null
    }

    "only one event loop probe can be outstanding and its peak survives completion" {
        val link = ZombiesLink()
        link.queueProbe(10) shouldBe true
        link.queueProbe(110) shouldBe false
        val stalled = link.take(200)
        stalled.loop shouldBe 190L
        ZombiesSpikeLog().record(200, 39, 101, stalled) shouldBe true
        link.ranProbe(320)
        link.queueProbe(400) shouldBe true
        link.ranProbe(404)
        link.take(500).loop shouldBe 310L
        link.take(600).loop shouldBe null
        link.queueProbe(700) shouldBe true
        link.sent(700, 701)
        link.detach()
        val disconnected = link.take(900)
        disconnected.loop shouldBe null
        disconnected.pending shouldBe null
    }
})
