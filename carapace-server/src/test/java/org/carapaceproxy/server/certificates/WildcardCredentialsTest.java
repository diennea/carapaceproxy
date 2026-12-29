/*
 * Licensed to Diennea S.r.l. under one
 * or more contributor license agreements. See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership. Diennea S.r.l. licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 *
 */
package org.carapaceproxy.server.certificates;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

import java.util.Properties;
import org.carapaceproxy.configstore.ConfigurationStore;
import org.carapaceproxy.configstore.PropertiesConfigurationStore;
import org.carapaceproxy.core.RuntimeServerConfiguration;
import org.carapaceproxy.server.config.ConfigurationNotValidException;
import org.junit.jupiter.api.Test;

/**
 * A wildcard ACME certificate needs the Route53 client, so it is rejected when no AWS credentials are set.
 */
class WildcardCredentialsTest {

    private static final String MISSING_CREDENTIALS = "For ACME wildcards certificates AWS Route53 credentials has to be set";

    private final DynamicCertificatesManager manager = new DynamicCertificatesManager(null);

    @Test
    void checkRejectsWildcardWithoutCredentials() throws ConfigurationNotValidException {
        final var configuration = wildcardConfiguration();
        final var error = assertThrows(ConfigurationNotValidException.class, () -> manager.checkWildcardCredentials(configuration.getCertificates()));
        assertEquals(MISSING_CREDENTIALS, error.getMessage());
    }

    @Test
    void reloadRejectsWildcardWithoutCredentials() throws ConfigurationNotValidException {
        manager.setConfigurationStore(mock(ConfigurationStore.class));
        final var configuration = wildcardConfiguration();
        final var error = assertThrows(ConfigurationNotValidException.class, () -> manager.reloadConfiguration(configuration));
        assertEquals(MISSING_CREDENTIALS, error.getMessage());
    }

    private static RuntimeServerConfiguration wildcardConfiguration() throws ConfigurationNotValidException {
        final var props = new Properties();
        props.setProperty("certificate.1.hostname", "*.example.com");
        props.setProperty("certificate.1.mode", "acme");
        final var configuration = new RuntimeServerConfiguration();
        configuration.configure(new PropertiesConfigurationStore(props));
        return configuration;
    }
}
