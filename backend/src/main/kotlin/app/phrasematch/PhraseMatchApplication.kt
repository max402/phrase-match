package app.phrasematch

import app.phrasematch.provider.live.DraftCommand
import kotlin.system.exitProcess
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication

@SpringBootApplication
class PhraseMatchApplication

fun main(args: Array<String>) {
    // The explicit owner draft command (#90): an exact leading `draft`
    // argument dispatches to DraftCommand before Spring starts, so the
    // generate and approve commands never boot the application context, the
    // database, or the HTTP server. Every other invocation — including the
    // normal startup the PoC smoke runs — goes to Spring exactly as before.
    if (args.firstOrNull() == "draft") {
        exitProcess(DraftCommand.run(args.copyOfRange(1, args.size), System.getenv(), System.`in`, System.out, System.err))
    }
    runApplication<PhraseMatchApplication>(*args)
}