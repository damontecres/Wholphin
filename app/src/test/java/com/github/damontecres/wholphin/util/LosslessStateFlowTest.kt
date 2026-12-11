package com.github.damontecres.wholphin.util

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The loss of the SyncPlay commands was caused by the SDK's [kotlinx.coroutines.flow.MutableStateFlow]
 * conflating the messages of a websocket burst: when the server sends the command and the group
 * state update in the same read, only the state update survived. These tests pin the
 * [LosslessStateFlow] behavior that the fix relies on: every value of a burst is buffered and
 * delivered, in order, to every collector
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LosslessStateFlowTest {
    @Test
    fun `A burst of values is delivered in order without conflation`() = runTest {
        val flow = LosslessStateFlow<String>("initial")
        val received = mutableListOf<String>()
        // Undispatched, so the collector is subscribed and parked before the burst is emitted
        val collector =
            launch(start = CoroutineStart.UNDISPATCHED) {
                flow.collect { received.add(it) }
            }
        // The replayed initial value is delivered synchronously on subscription
        assertEquals(listOf("initial"), received)

        // The collector is parked on the test dispatcher, so every value is buffered before any
        // of them is delivered: a conflating flow would keep only the last one
        for (i in 1..50) {
            flow.tryEmitValue("message $i")
        }
        runCurrent()

        assertEquals(listOf("initial") + (1..50).map { "message $it" }, received)
        collector.cancel()
    }

    @Test
    fun `Every collector receives the whole burst`() = runTest {
        val flow = LosslessStateFlow<Int>(0)
        val receivedA = mutableListOf<Int>()
        val receivedB = mutableListOf<Int>()
        val a =
            launch(start = CoroutineStart.UNDISPATCHED) {
                flow.collect { receivedA.add(it) }
            }
        val b =
            launch(start = CoroutineStart.UNDISPATCHED) {
                flow.collect { receivedB.add(it) }
            }

        for (i in 1..20) {
            flow.tryEmitValue(i)
        }
        runCurrent()

        assertEquals((0..20).toList(), receivedA)
        assertEquals((0..20).toList(), receivedB)
        a.cancel()
        b.cancel()
    }

    @Test
    fun `A new collector sees the latest value like a state flow`() = runTest {
        val flow = LosslessStateFlow<String>("initial")
        flow.tryEmitValue("a")
        flow.tryEmitValue("b")
        assertEquals("b", flow.value)

        val received = mutableListOf<String>()
        val collector =
            launch(start = CoroutineStart.UNDISPATCHED) {
                flow.collect { received.add(it) }
            }
        runCurrent()

        assertEquals(listOf("b"), received)
        collector.cancel()
    }

    @Test
    fun `Values emitted in bursts over time keep their order`() = runTest {
        val flow = LosslessStateFlow<Int>(0)
        val received = mutableListOf<Int>()
        val collector =
            launch(start = CoroutineStart.UNDISPATCHED) {
                flow.collect { received.add(it) }
            }

        for (i in 1..10) {
            flow.tryEmitValue(i)
        }
        runCurrent()
        for (i in 11..30) {
            flow.tryEmitValue(i)
        }
        runCurrent()

        assertEquals((0..30).toList(), received)
        collector.cancel()
    }
}
