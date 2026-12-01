package com.planlock.app.setup;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class ConnectionDocumentTest {
    @Test void independentPrivatePluginSourceEnablesLanWhilePublicApiRemainsHttps() {
        var result=SetupService.connection("实例","https://example.org/api/v1/","http://plugins.lan:8080/catalog");
        assertThat(result.get("apiBaseUrl")).isEqualTo("https://example.org/api/v1/");
        assertThat(result.get("pluginsCatalogUrl")).isEqualTo("http://plugins.lan:8080/catalog/");
        assertThat(result.get("lanAllowed")).isEqualTo(true);
    }
    @Test void publicHttpPluginOverrideAndCredentialUrlsAreRejected() {
        for(String override:java.util.List.of("http://plugins.example.org/catalog", "https://" + "name:secret@plugins.example.org/catalog", "https://plugins.example.org/catalog?token=secret", "http://[2001:db8::1]/catalog")) {
            assertThatThrownBy(()->SetupService.connection("实例","https://example.org",override)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        }
    }
    @Test void publicIpv6HttpsAndLinkLocalHttpMatchClientSchema() {
        assertThat(SetupService.connection("实例","https://[2001:db8::1]","").get("lanAllowed")).isEqualTo(false);
        assertThat(SetupService.connection("实例","http://[fe80::1]:8080","").get("lanAllowed")).isEqualTo(true);
        assertThat(SetupService.connection("实例","http://169.254.1.8:8080","").get("lanAllowed")).isEqualTo(true);
    }
    @Test void percentEncodedPluginUrlMustStillFitClientLengthLimit() {
        assertThatThrownBy(()->SetupService.connection("实例","https://example.org","https://plugins.example.org/"+"序".repeat(700)))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
    }
    @Test void scopedIpv6IsRejectedBecauseAppHttpUrlDoesNotSupportZoneIds() {
        assertThatThrownBy(()->SetupService.connection("实例","http://[fe80::1%251]:8080", ""))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
    }
    @Test void compactConnectUriSupportsUrlNameAndShortAliasParamsAndEnforcesEndpointSecurity() {
        String uri=SetupService.connectUri("我的 知序","http://192.168.1.8:8080");
        assertThat(uri).isEqualTo("oriva://connect?url=http%3A%2F%2F192.168.1.8%3A8080&name=%E6%88%91%E7%9A%84%20%E7%9F%A5%E5%BA%8F");
        var parsed=SetupService.parseConnectUri(uri,"");
        assertThat(parsed.get("instanceLabel")).isEqualTo("我的 知序");
        assertThat(parsed.get("apiBaseUrl")).isEqualTo("http://192.168.1.8:8080/api/v1/");
        assertThat(parsed.get("lanAllowed")).isEqualTo(true);

        var shortAlias=SetupService.parseConnectUri("oriva://connect?u=https%3A%2F%2Foriva.example.org&n=%E4%B9%A6%E6%88%BF","");
        assertThat(shortAlias.get("instanceLabel")).isEqualTo("书房");
        assertThat(shortAlias.get("apiBaseUrl")).isEqualTo("https://oriva.example.org/api/v1/");
        assertThat(shortAlias.get("lanAllowed")).isEqualTo(false);

        assertThatThrownBy(()->SetupService.parseConnectUri("oriva://connect?url=http%3A%2F%2Fexample.org&name=Bad",""))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        assertThatThrownBy(()->SetupService.parseConnectUri("https://example.org",""))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);

        // Outer structural constraints & duplicate/unknown params (Finding 4)
        for (String badUri : java.util.List.of(
                "oriva://connect/extra?url=https%3A%2F%2Foriva.example.org",
                "oriva://connect/?url=https%3A%2F%2Foriva.example.org",
                "oriva://connect?url=https%3A%2F%2Foriva.example.org#fragment",
                "oriva://user@connect?url=https%3A%2F%2Foriva.example.org",
                "oriva://connect:8080?url=https%3A%2F%2Foriva.example.org",
                "oriva://connect?url=https%3A%2F%2Foriva.example.org&u=https%3A%2F%2Fother.example.org",
                "oriva://connect?url=https%3A%2F%2Foriva.example.org&url=https%3A%2F%2Foriva.example.org",
                "oriva://connect?url=https%3A%2F%2Foriva.example.org&name=A&n=B",
                "oriva://connect?url=https%3A%2F%2Foriva.example.org&extra=1",
                "oriva://connect?url=https%3A%2F%2Foriva.example.org&")) {
            assertThatThrownBy(()->SetupService.parseConnectUri(badUri,""))
                    .as(badUri)
                    .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        }

        // Numeric public IPv4 (decimal / hex) and IPv4-mapped IPv6 checked strictly without DNS
        assertThat(SetupService.isLanHost("134744072")).isFalse();
        assertThat(SetupService.isLanHost("0x08080808")).isFalse();
        assertThat(SetupService.isLanHost("2130706433")).isTrue();
        assertThat(SetupService.isLanHost("0x7f000001")).isTrue();
        assertThat(SetupService.isLanHost("::ffff:127.0.0.1")).isTrue();
        assertThat(SetupService.isLanHost("::ffff:192.168.1.5")).isTrue();
        assertThat(SetupService.isLanHost("::ffff:8.8.8.8")).isFalse();
        assertThat(SetupService.isLanHost("0177.0.0.1")).isFalse();
        assertThat(SetupService.isLanHost("02130706433")).isFalse();
        assertThat(SetupService.isLanHost("999.0.0.1")).isFalse();
        assertThat(SetupService.isLanHost("192.168.1.5::1")).isFalse();
        assertThat(SetupService.isLanHost("nas")).isTrue();
        assertThatThrownBy(()->SetupService.connection("实例","http://134744072:8080",""))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
    }
}
