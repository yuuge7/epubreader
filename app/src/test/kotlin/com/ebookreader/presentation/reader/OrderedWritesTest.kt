package com.ebookreader.presentation.reader

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Collections

class OrderedWritesTest {

    @Test
    fun `writes land in the order they were asked for`() = runBlocking {
        val landed = Collections.synchronizedList(mutableListOf<Int>())
        val writes = OrderedWrites(CoroutineScope(SupervisorJob() + Dispatchers.Default))
        val last = (0 until 50).map { i -> writes.launch { delay(if (i % 5 == 0) 3 else 0); landed += i } }.last()
        last.join()
        assertEquals((0 until 50).toList(), landed.toList())
    }
}
