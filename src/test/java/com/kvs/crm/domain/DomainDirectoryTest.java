package com.kvs.crm.domain;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class DomainDirectoryTest {

    @Test
    void aHostIsReducedToTheNameTheTableHolds() {
        assertThat(DomainDirectory.normalise("CRM.Acme.Example.test")).isEqualTo("crm.acme.example.test");
        assertThat(DomainDirectory.normalise("crm.acme.example.test:443")).isEqualTo("crm.acme.example.test");
        assertThat(DomainDirectory.normalise("crm.acme.example.test.")).isEqualTo("crm.acme.example.test");
        assertThat(DomainDirectory.normalise("  ")).isNull();
        assertThat(DomainDirectory.normalise(null)).isNull();
        assertThat(DomainDirectory.normalise("[::1]:8100")).isEqualTo("[::1]");
    }
}
