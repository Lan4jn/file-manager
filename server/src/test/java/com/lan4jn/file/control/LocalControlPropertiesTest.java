package com.lan4jn.file.control;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.context.ConfigurationPropertiesAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

class LocalControlPropertiesTest {
    @ParameterizedTest
    @ValueSource(strings = {"0.0.0.0", "192.0.2.5", "::1", "localhost", "127.0.0.2"})
    void rejectsAnyAddressOtherThanTheExactIpv4Loopback(String address) {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(ConfigurationPropertiesAutoConfiguration.class))
                .withBean(LocalControlProperties.class)
                .withPropertyValues("storage.control.host=" + address)
                .run(context -> assertThat(context.getStartupFailure()).isNotNull()
                        .hasRootCauseMessage("storage.control.host 只允许 127.0.0.1"));
    }
}
