package com.kvs.crm.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kvs.core.logging.RequestAndRepositoryLoggingAspect;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

/** The logger that writes bodies is there only when it is asked for */
class BodyLoggingSwitchTest {

    final ApplicationContextRunner app = new ApplicationContextRunner()
            .withUserConfiguration(BodyLoggingSwitch.class)
            .withBean(RequestAndRepositoryLoggingAspect.class, () -> new RequestAndRepositoryLoggingAspect(new ObjectMapper()));

    @Test
    void itIsRemovedUnlessTheSettingIsTrue() {
        app.run(c -> assertThat(c).doesNotHaveBean(RequestAndRepositoryLoggingAspect.class));
        app.withPropertyValues("crm.log-bodies=false").run(c -> assertThat(c).doesNotHaveBean(RequestAndRepositoryLoggingAspect.class));
        app.withPropertyValues("crm.log-bodies=true").run(c -> assertThat(c).hasSingleBean(RequestAndRepositoryLoggingAspect.class));
    }
}
