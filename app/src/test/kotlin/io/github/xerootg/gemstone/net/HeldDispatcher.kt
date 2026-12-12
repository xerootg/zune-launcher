package io.github.xerootg.gemstone.net

import kotlinx.coroutines.CoroutineDispatcher
import java.util.Collections
import kotlin.coroutines.CoroutineContext

/** A dispatcher that runs nothing until the test says which piece of work goes next. */
class HeldDispatcher : CoroutineDispatcher() {
    val queue: MutableList<Runnable> = Collections.synchronizedList(ArrayList())

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        queue += block
    }

    /** Runs the piece of work at [index] in the queue, on the caller's thread. */
    fun run(index: Int = 0) = queue.removeAt(index).run()
}
