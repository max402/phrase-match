package app.phrasematch

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication

@SpringBootApplication
class PhraseMatchApplication

fun main(args: Array<String>) {
    runApplication<PhraseMatchApplication>(*args)
}
