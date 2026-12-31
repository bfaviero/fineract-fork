/**
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements. See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership. The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License. You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package org.apache.fineract.infrastructure.security.api;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.apache.fineract.infrastructure.core.config.FineractProperties;
import org.apache.fineract.infrastructure.core.domain.FineractPlatformTenant;
import org.apache.fineract.infrastructure.core.domain.TenantOidcConfig;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.infrastructure.security.domain.OidcFederationType;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.infrastructure.security.service.TenantOidcConfigService;
import org.apache.fineract.useradministration.domain.AppUser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

/**
 * Checks the issuer and key set addresses a tenant admin may save. The resource is wired by Spring, as in the
 * application, so that it receives every collaborator it declares.
 */
@SpringJUnitConfig(TenantOidcConfigApiResourceValidationTest.TestConfig.class)
class TenantOidcConfigApiResourceValidationTest {

    private static final String OWN_TENANT = "acme";
    private static final String OTHER_TENANT = "globex";
    private static final String OTHER_TENANT_STATIC_ISSUER = "https://idp.globex.example";
    private static final String OWN_TENANT_STATIC_ISSUER = "https://idp.acme.example";
    // 203.0.113.0/24 is TEST-NET-3: a public address literal, so no DNS lookup is needed
    private static final String PUBLIC_ISSUER = "https://203.0.113.10/realms/acme";
    private static final String PUBLIC_JWKS = "https://203.0.113.10/realms/acme/protocol/openid-connect/certs";

    @Configuration
    @Import(TenantOidcConfigApiResource.class)
    static class TestConfig {

        @Bean
        PlatformSecurityContext platformSecurityContext() {
            return mock(PlatformSecurityContext.class);
        }

        @Bean
        TenantOidcConfigService tenantOidcConfigService() {
            return mock(TenantOidcConfigService.class);
        }

        @Bean
        FineractProperties fineractProperties() {
            FineractProperties properties = new FineractProperties();
            bind(properties, false);
            return properties;
        }
    }

    @Autowired
    private TenantOidcConfigApiResource resource;
    @Autowired
    private PlatformSecurityContext context;
    @Autowired
    private TenantOidcConfigService service;
    @Autowired
    private FineractProperties fineractProperties;

    @BeforeEach
    void setUp() {
        reset(context, service);
        ThreadLocalContextUtil.setTenant(new FineractPlatformTenant(1L, OWN_TENANT, "Acme", "UTC", null));
        when(context.authenticatedUser()).thenReturn(mock(AppUser.class));
        when(service.findByIssuerUri(anyString())).thenReturn(Optional.empty());
        when(service.findByTenantId(anyString())).thenReturn(Optional.empty());
        when(service.save(any(TenantOidcConfig.class))).thenAnswer(inv -> inv.getArgument(0));
    }

    @AfterEach
    void tearDown() {
        bind(fineractProperties, false);
        ThreadLocalContextUtil.reset();
    }

    private static void bind(FineractProperties properties, boolean allowPrivateAddresses) {
        Map<String, String> values = new HashMap<>();
        values.put("fineract.security.oidc-federation.enabled", "true");
        values.put("fineract.security.oidc-federation.allow-private-addresses", String.valueOf(allowPrivateAddresses));
        values.put("fineract.security.oidc-federation.issuers[0].issuer-uri", OTHER_TENANT_STATIC_ISSUER);
        values.put("fineract.security.oidc-federation.issuers[0].tenant-id", OTHER_TENANT);
        values.put("fineract.security.oidc-federation.issuers[1].issuer-uri", OWN_TENANT_STATIC_ISSUER);
        values.put("fineract.security.oidc-federation.issuers[1].tenant-id", OWN_TENANT);
        new Binder(new MapConfigurationPropertySource(values)).bind("fineract", Bindable.ofInstance(properties));
    }

    private static String body(String issuerUri, String jwksUri) {
        return "{\"providerType\":\"GENERIC\",\"issuerUri\":\"" + issuerUri + "\",\"clientId\":\"fineract\""
                + (jwksUri == null ? "" : ",\"jwksUri\":\"" + jwksUri + "\"") + "}";
    }

    private static TenantOidcConfig existing(String issuerUri, String jwksUri) {
        return TenantOidcConfig.builder().id(7L).tenantId(OWN_TENANT).providerType(OidcFederationType.GENERIC).issuerUri(issuerUri)
                .clientId("fineract").jwksUri(jwksUri).usernameClaim("preferred_username").scopes("openid").enabled(true).build();
    }

    private void assertRejected(Runnable call) {
        assertThatThrownBy(call::run).isInstanceOf(PlatformApiDataValidationException.class);
        verify(service, never()).save(any());
    }

    // ---------------------------------------------------------------- issuer owned by another tenant

    @Test
    void createRejectsIssuerOfAnotherTenantsStaticIssuer() {
        assertRejected(() -> resource.create(OWN_TENANT, body(OTHER_TENANT_STATIC_ISSUER, PUBLIC_JWKS)));
    }

    @Test
    void updateRejectsIssuerOfAnotherTenantsStaticIssuer() {
        when(service.findByTenantId(OWN_TENANT)).thenReturn(Optional.of(existing(PUBLIC_ISSUER, PUBLIC_JWKS)));

        assertRejected(() -> resource.update(OWN_TENANT, "{\"issuerUri\":\"" + OTHER_TENANT_STATIC_ISSUER + "\"}"));
    }

    @Test
    void createRejectsIssuerSavedForAnotherTenant() {
        when(service.findByIssuerUri(PUBLIC_ISSUER)).thenReturn(Optional.of(TenantOidcConfig.builder().id(9L).tenantId(OTHER_TENANT)
                .providerType(OidcFederationType.GENERIC).issuerUri(PUBLIC_ISSUER).enabled(true).build()));

        assertRejected(() -> resource.create(OWN_TENANT, body(PUBLIC_ISSUER, PUBLIC_JWKS)));
    }

    @Test
    void createAcceptsStaticIssuerOfOwnTenant() {
        resource.create(OWN_TENANT, body(OWN_TENANT_STATIC_ISSUER.replace("idp.acme.example", "203.0.113.11"), PUBLIC_JWKS));
        resource.create(OWN_TENANT, body(PUBLIC_ISSUER, PUBLIC_JWKS));

        verify(service, org.mockito.Mockito.times(2)).save(any());
    }

    // ---------------------------------------------------------------- addresses the server would fetch

    @Test
    void createRejectsJwksUriOnCloudMetadataAddress() {
        assertRejected(() -> resource.create(OWN_TENANT, body(PUBLIC_ISSUER, "http://169.254.169.254/latest/meta-data/")));
    }

    @Test
    void createRejectsJwksUriOnLoopback() {
        assertRejected(() -> resource.create(OWN_TENANT, body(PUBLIC_ISSUER, "https://127.0.0.1/certs")));
    }

    @Test
    void createRejectsIssuerUriOnPrivateAddressWhenItIsUsedForDiscovery() {
        assertRejected(() -> resource.create(OWN_TENANT, body("https://10.0.0.5/realms/acme", null)));
    }

    @Test
    void createRejectsPlainHttpIssuerUri() {
        assertRejected(() -> resource.create(OWN_TENANT, body("http://203.0.113.10/realms/acme", PUBLIC_JWKS)));
    }

    @Test
    void createRejectsPlainHttpJwksUri() {
        assertRejected(() -> resource.create(OWN_TENANT, body(PUBLIC_ISSUER, "http://203.0.113.10/certs")));
    }

    @Test
    void updateRejectsJwksUriOnLoopback() {
        when(service.findByTenantId(OWN_TENANT)).thenReturn(Optional.of(existing(PUBLIC_ISSUER, PUBLIC_JWKS)));

        assertRejected(() -> resource.update(OWN_TENANT, "{\"jwksUri\":\"https://127.0.0.1/certs\"}"));
    }

    // ---------------------------------------------------------------- behaviour that stays

    @Test
    void createAcceptsHttpsConfigOnPublicAddresses() {
        resource.create(OWN_TENANT, body(PUBLIC_ISSUER, PUBLIC_JWKS));

        verify(service).save(any());
    }

    @Test
    void createAcceptsEmptyJwksUri() {
        resource.create(OWN_TENANT, body(PUBLIC_ISSUER, ""));

        verify(service).save(any());
    }

    @Test
    void updateOfOtherFieldsKeepsAddressesSavedEarlier() {
        when(service.findByTenantId(OWN_TENANT)).thenReturn(Optional.of(existing("http://10.0.0.5/realms/acme", "http://10.0.0.5/certs")));

        resource.update(OWN_TENANT, "{\"enabled\":false}");

        verify(service).save(any());
    }

    @Test
    void privateAndPlainHttpAddressesAreAcceptedWhenTheOperatorAllowsThem() {
        bind(fineractProperties, true);

        resource.create(OWN_TENANT, body("http://10.0.0.5/realms/acme", "http://127.0.0.1:8080/certs"));

        verify(service).save(any());
    }
}
