package org.rtspmic.core.util

/** Minimal logging façade so that :core has no Android dependency. */
interface Logger {
    enum class Level { DEBUG, INFO, WARN, ERROR }

    fun log(level: Level, tag: String, message: String, error: Throwable? = null)

    fun d(tag: String, msg: String) = log(Level.DEBUG, tag, msg)
    fun i(tag: String, msg: String) = log(Level.INFO, tag, msg)
    fun w(tag: String, msg: String, t: Throwable? = null) = log(Level.WARN, tag, msg, t)
    fun e(tag: String, msg: String, t: Throwable? = null) = log(Level.ERROR, tag, msg, t)

    companion object {
        val NONE: Logger = object : Logger {
            override fun log(level: Level, tag: String, message: String, error: Throwable?) {}
        }
        val STDOUT: Logger = object : Logger {
            override fun log(level: Level, tag: String, message: String, error: Throwable?) {
                println("[$level] $tag: $message" + (error?.let { " (${it.javaClass.simpleName}: ${it.message})" } ?: ""))
            }
        }
    }
}
