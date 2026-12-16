package com.mvuzo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mvuzo.demo.NightlyReset;
import com.mvuzo.ledger.Ledger;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

// Starts the whole app for this test with its own throwaway database, the public demo switched on,
// photos not kept, and at most 2 demos per visitor per hour (so the limit is quick to reach)
@SpringBootTest(properties = {
        "mvuzo.embedded-db.enabled=true",
        "mvuzo.embedded-db.persistent=false",
        "mvuzo.seed-demo=false",
        "mvuzo.keep-selfies=false",
        "mvuzo.storage-dir=target/public-demo-selfies",
        "mvuzo.fake-provider.auto-settle=false",
        "mvuzo.webhook-secret=test-secret",
        "mvuzo.public-demo.enabled=true",
        "mvuzo.public-demo.per-visitor-per-hour=2"
})
// MockMvc lets the test call the app's web addresses without a real browser or network
@AutoConfigureMockMvc
class PublicDemoTest {

    // The parts of the app the test uses (Spring fills these in)
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired Ledger ledger;
    @Autowired NightlyReset reset;

    @Test
    // The public demo from start to finish
    void eachVisitorGetsTheirOwnCompanyAndItIsWipedAtNight() throws Exception {
        // The pages can see the demo is switched on
        mvc.perform(get("/api/demo")).andExpect(jsonPath("$.enabled").value(true));

        // One visitor starts two demos and gets two different companies, each with 5 workers and their app links
        JsonNode first = start("10.0.0.1");
        JsonNode second = start("10.0.0.1");
        assertThat(first.get("employerKey").asText()).isNotEqualTo(second.get("employerKey").asText());
        assertThat(first.get("workers")).hasSize(5);
        assertThat(first.get("workers").get(0).get("link").asText()).startsWith("/app/#t=wrk_");

        // The key opens that company's dashboard, and the worker link opens the worker app in demo mode
        mvc.perform(get("/api/employer/dashboard").header("X-Api-Key", first.get("employerKey").asText()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.ledger.balanced").value(true));
        String token = first.get("workers").get(0).get("link").asText().substring("/app/#t=".length());
        mvc.perform(get("/api/worker/me").header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.demoMode").value(true));

        // The lender link opens the lender's page, showing the money its workers took early.
        // Strangers can't open real lender accounts on the demo.
        String lender = first.get("lenderLink").asText().substring("/lender.html#k=".length());
        mvc.perform(get("/api/lender/dashboard").header("X-Lender-Key", lender))
                .andExpect(status().isOk()).andExpect(jsonPath("$.agreements[0].facility.status").value("ACTIVE"));
        mvc.perform(post("/api/lenders/sign-up").contentType("application/json")
                        .content("{\"name\":\"X\",\"ncrNumber\":\"NCRCP1\",\"contactEmail\":\"a@example.com\"}"))
                .andExpect(status().isNotFound());
        // With no staff key set, the staff pages are shut
        mvc.perform(get("/api/staff/lenders").header("X-Staff-Key", "")).andExpect(status().isUnauthorized());

        // A third from the same visitor within the hour is refused; someone else can still start one
        mvc.perform(post("/api/demo/start").with(r -> { r.setRemoteAddr("10.0.0.1"); return r; }))
                .andExpect(status().isTooManyRequests());
        start("10.0.0.2");

        // Photos aren't kept in the public demo
        // The photo folder is empty (or was never made)
        Path dir = Path.of("target/public-demo-selfies");
        assertThat(!Files.exists(dir) || Files.list(dir).findAny().isEmpty()).isTrue();

        // Run the nightly wipe: no companies, no ledger entries, the ledger total is 0, and old keys stop working
        reset.wipe();
        assertThat(jdbc.queryForObject("select count(*) from employer", Long.class)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from posting", Long.class)).isZero();
        assertThat(ledger.grandTotal()).isEqualByComparingTo("0");
        mvc.perform(get("/api/employer/dashboard").header("X-Api-Key", first.get("employerKey").asText()))
                .andExpect(status().isUnauthorized());

        // The ledger is still append-only during the day
        // After the wipe, a new demo works, and deleting ledger entries is still refused
        start("10.0.0.3");
        assertThatThrownBy(() -> jdbc.update("delete from posting")).rootCause().hasMessageContaining("append-only");
    }

    // Start a demo as if from this internet address, expect 201 Created, and read the answer
    private JsonNode start(String address) throws Exception {
        String body = mvc.perform(post("/api/demo/start").with(r -> { r.setRemoteAddr(address); return r; }))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return json.readTree(body);
    }
}
