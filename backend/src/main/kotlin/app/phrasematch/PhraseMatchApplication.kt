package app.phrasematch

import app.phrasematch.provider.live.DraftCommand
import ch.qos.logback.classic.Level
import kotlin.system.exitProcess
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication

@SpringBootApplication
class PhraseMatchApplication

/** The draft command runs without Spring, where logback would print DEBUG to stdout. */
internal fun silenceDraftLogging() {
    (LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as ch.qos.logback.classic.Logger).level = Level.OFF
}

fun main(args: Array<String>) {
    // The explicit owner draft command (#90): an exact leading `draft`
    // argument dispatches to DraftCommand before Spring starts, so the
    // generate and approve commands never boot the application context, the
    // database, or the HTTP server. Every other invocation — including the
    // normal startup the PoC smoke runs — goes to Spring exactly as before.
    if (args.firstOrNull() == "draft") {
        silenceDraftLogging()
        exitProcess(DraftCommand.run(args.copyOfRange(1, args.size), System.getenv(), System.`in`, System.out, System.err))
    }
    runApplication<PhraseMatchApplication>(*args)
}
