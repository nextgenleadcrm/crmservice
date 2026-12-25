package com.kvs.crm.booking;

import com.kvs.crm.TestClockConfig;
import com.kvs.crm.auth.service.AuthService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * GET /booking/appointments through HTTP: one day ({@code date}, what old apps send), or a range ({@code from} and
 * {@code to}) for the week and month views of the Appointments page. Reads only: it books nothing.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(TestClockConfig.class)
class AppointmentRangeIT {

    @Autowired MockMvc mvc;
    @Autowired AuthService auth;

    private String bearer;

    @BeforeEach
    void signIn() {
        bearer = "Bearer " + auth.login("manager@acme.example.test", "dev-only-password").accessToken();
    }

    private ResultActions call(String query) throws Exception {
        return mvc.perform(get("/api/v1/booking/appointments?" + query).header("Authorization", bearer));
    }

    @Test
    void oneDayStillWorksAsBefore() throws Exception {
        call("date=2026-12-07&scope=all").andExpect(status().isOk()).andExpect(jsonPath("$").isArray());
    }

    @Test
    void aWeekAndASixWeekMonthGridAreOneCallEach() throws Exception {
        call("from=2026-12-07&to=2026-12-13&scope=all").andExpect(status().isOk()).andExpect(jsonPath("$").isArray());
        call("from=2026-11-30&to=2027-01-10&scope=all").andExpect(status().isOk());
    }

    @Test
    void aRangeThatIsTooLongBackwardsHalfGivenOrMixedIsRefused() throws Exception {
        call("from=2026-11-30&to=2027-01-11").andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").value("range_too_long"));
        call("from=2026-12-13&to=2026-12-07").andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").value("bad_range"));
        call("from=2026-12-07").andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").value("date_required"));
        call("date=2026-12-07&from=2026-12-07&to=2026-12-13").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("bad_range"));
        call("scope=all").andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").value("date_required"));
    }
}
