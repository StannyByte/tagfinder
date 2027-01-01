package dev.stannybyte.tiledogs
import org.junit.Assert.*
import org.junit.Test
class TrackerDragOrderTest {
    @Test fun dropWorksBothDirectionsAndAcrossGridRows() {
        val ids=listOf("a","b","c","d","e")
        assertEquals(listOf("b","c","d","a","e"),TrackerDragOrder.move(ids,"a","d"))
        assertEquals(listOf("a","e","b","c","d"),TrackerDragOrder.move(ids,"e","b"))
        assertEquals(listOf("a","b","c","d","e"),ids)
    }
    @Test fun invalidDropNeverMutatesOrder(){
        val ids=listOf("a","b")
        assertSame(ids,TrackerDragOrder.move(ids,"a","missing"))
        assertSame(ids,TrackerDragOrder.move(ids,"b","b"))
        assertSame(ids,TrackerDragOrder.move(ids,"missing","a"))
    }
}
