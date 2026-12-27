package mix

import java.util.concurrent.Executor
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock

interface Label { fun print(copies: Int) }

/** Uses what Kotlin writes differently, and calls Java and is called from it. */
class Shelf(private val executor: Executor, private val box: Box?) {
  private val lock = ReentrantLock()
  private var count = 0
  val size: Int get() { step(9); return count }

  /** Puts a thing on the shelf. */
  fun put(name: String?): Int {
    val known = name ?: return -1
    if (known.isEmpty()) step(1) else step(2)
    lock.withLock { step(3) }
    synchronized(this) { step(4) }
    box?.let { it.open(known) }
    for (letter in known) step(5)
    when (count) {
      1 -> step(6)
      else -> step(7)
    }
    count += 1
    executor.execute { step(8) }
    thread { step(8) }
    listOf(1, 2).forEach { step(it) }
    known.shout()
    val total = size
    return total
  }

  fun step(number: Int) { println(number); println() }
}

fun String.shout() { println(this); println(this) }

class Sticker : Label {
  override fun print(copies: Int) { println(copies); println() }
}
