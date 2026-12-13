package com.kvs.crm.domain;

import com.kvs.crm.channel.service.ChannelSettings;
import com.kvs.crm.web.PublicUrls;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The address a wrong-domain refusal names is the account's own tenant's (plan 25, §5.4), never the host's owner's. */
class HostRulesTest {

    @Test
    void aWrongDomainNamesTheAccountsOwnAddressNotTheOtherTenantsHost() {
        DomainDirectory domains = mock(DomainDirectory.class);
        PublicUrls urls = mock(PublicUrls.class);
        ChannelSettings settings = mock(ChannelSettings.class);
        when(domains.tenantFor("beta.example.test")).thenReturn(Optional.of("beta-tenant"));
        when(urls.appOrigin("acme-tenant")).thenReturn("https://acme.example.test");

        HostRules rules = new HostRules(domains, urls, settings, "enforce");
        HostRules.Check check = rules.check("beta.example.test", "acme-tenant");

        assertThat(check.verdict()).isEqualTo(HostRules.Verdict.WRONG_DOMAIN);
        assertThat(check.address()).isEqualTo("https://acme.example.test");
        verify(urls).appOrigin("acme-tenant");
    }
}
