package app.phrasematch.http

import org.junit.jupiter.api.Test
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders

/**
 * Standalone MVC slice: exercises the controller without a Spring context,
 * so liveness testing stays independent of database setup by construction.
 */
class HealthControllerTest {
    private val mockMvc = MockMvcBuilders.standaloneSetup(HealthController()).build()

    @Test
    fun `health returns 200 with status ok body`() {
        mockMvc.perform(get("/health"))
            .andExpect(status().isOk)
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
            .andExpect(content().json("""{"status":"ok"}"""))
            .andExpect(content().string("""{"status":"ok"}"""))
    }
}
