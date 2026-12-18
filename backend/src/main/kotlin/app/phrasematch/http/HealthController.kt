package app.phrasematch.http

import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController

/**
 * Local liveness endpoint. Must stay independent of provider and database
 * setup, per the PoC contract (`GET /health` -> `200 {"status":"ok"}`).
 */
@RestController
class HealthController {
    @GetMapping("/health")
    fun health(): Map<String, String> = mapOf("status" to "ok")
}
