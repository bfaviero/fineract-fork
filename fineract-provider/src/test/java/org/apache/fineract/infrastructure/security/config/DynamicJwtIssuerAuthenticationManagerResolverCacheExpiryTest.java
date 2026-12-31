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
package org.apache.fineract.infrastructure.security.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.common.base.Ticker;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.PlainJWT;
import java.time.Duration;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.apache.fineract.infrastructure.core.config.FineractProperties;
import org.apache.fineract.infrastructure.core.config.FineractProperties.FineractSecurityProperties.FineractSecurityOidcFederationProperties;
import org.apache.fineract.infrastructure.core.domain.TenantOidcConfig;
import org.apache.fineract.infrastructure.security.converter.FineractOidcJwtAuthenticationConverter;
import org.apache.fineract.infrastructure.security.domain.OidcFederationType;
import org.apache.fineract.infrastructure.security.service.TenantOidcConfigService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;

/**
 * A config disabled or deleted through another instance is evicted only there, so the cached
 * {@link AuthenticationManager} of this instance must expire on its own.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class DynamicJwtIssuerAuthenticationManagerResolverCacheExpiryTest {

    private static final String ISSUER = "https://keycloak.example.com/realms/tenant-a";
    private static final String JWKS_URI = "https://keycloak.example.com/realms/tenant-a/protocol/openid-connect/certs";

    @Mock
    private TenantOidcConfigService tenantOidcConfigService;
    @Mock
    private FineractOidcJwtAuthenticationConverter jwtConverter;
    @Mock
    private FineractProperties fineractProperties;
    @Mock
    private FineractProperties.FineractSecurityProperties securityProps;
    @Mock
    private FineractSecurityOidcFederationProperties oidcProps;
    @Spy
    private FakeTicker ticker = new FakeTicker();

    @InjectMocks
    private DynamicJwtIssuerAuthenticationManagerResolver resolver;

    @BeforeEach
    void setUp() {
        when(fineractProperties.getSecurity()).thenReturn(securityProps);
        when(securityProps.getOidcFederation()).thenReturn(oidcProps);
        when(oidcProps.getIssuers()).thenReturn(List.of());
    }

    @Test
    void reusesCachedManagerWithinTimeToLive() {
        when(tenantOidcConfigService.findByIssuerUri(ISSUER)).thenReturn(Optional.of(keycloakConfig()));
        MockHttpServletRequest request = requestWithBearerToken(ISSUER);

        AuthenticationManager first = resolver.resolve(request);
        ticker.advance(Duration.ofSeconds(30));
        AuthenticationManager second = resolver.resolve(request);

        assertThat(second).isSameAs(first);
        verify(tenantOidcConfigService, times(1)).findByIssuerUri(ISSUER);
    }

    @Test
    void rejectsIssuerOnceCachedManagerExpiresAfterConfigWasRemovedElsewhere() {
        when(tenantOidcConfigService.findByIssuerUri(ISSUER)).thenReturn(Optional.of(keycloakConfig()), Optional.empty());
        MockHttpServletRequest request = requestWithBearerToken(ISSUER);

        assertThat(resolver.resolve(request)).isNotNull();
        ticker.advance(Duration.ofMinutes(2));

        assertThatThrownBy(() -> resolver.resolve(request)).isInstanceOf(OAuth2AuthenticationException.class)
                .satisfies(e -> assertThat(((OAuth2AuthenticationException) e).getError().getErrorCode()).isEqualTo("unknown_issuer"));
    }

    @Test
    void cacheHitsDoNotExtendTimeToLiveOfCachedManager() {
        when(tenantOidcConfigService.findByIssuerUri(ISSUER)).thenReturn(Optional.of(keycloakConfig()), Optional.empty());
        MockHttpServletRequest request = requestWithBearerToken(ISSUER);

        AuthenticationManager first = resolver.resolve(request);
        ticker.advance(Duration.ofSeconds(40));
        assertThat(resolver.resolve(request)).isSameAs(first);
        ticker.advance(Duration.ofSeconds(40));

        assertThatThrownBy(() -> resolver.resolve(request)).isInstanceOf(OAuth2AuthenticationException.class)
                .satisfies(e -> assertThat(((OAuth2AuthenticationException) e).getError().getErrorCode()).isEqualTo("unknown_issuer"));
    }

    @Test
    void localEvictionDuringBuildIsNotUndoneByTheBuild() throws Exception {
        CountDownLatch buildStarted = new CountDownLatch(1);
        CountDownLatch releaseBuild = new CountDownLatch(1);
        when(tenantOidcConfigService.findByIssuerUri(ISSUER)).thenAnswer(invocation -> {
            buildStarted.countDown();
            assertThat(releaseBuild.await(10, TimeUnit.SECONDS)).isTrue();
            return Optional.of(keycloakConfig());
        }).thenReturn(Optional.empty());
        MockHttpServletRequest request = requestWithBearerToken(ISSUER);

        Thread build = new Thread(() -> resolver.resolve(request));
        build.start();
        assertThat(buildStarted.await(10, TimeUnit.SECONDS)).isTrue();
        // The config is disabled locally while the manager is still being built from the old config
        Thread evict = new Thread(() -> resolver.evictFromCache(ISSUER));
        evict.start();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (evict.isAlive() && evict.getState() != Thread.State.WAITING && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        releaseBuild.countDown();
        build.join(10_000);
        evict.join(10_000);

        assertThatThrownBy(() -> resolver.resolve(request)).isInstanceOf(OAuth2AuthenticationException.class)
                .satisfies(e -> assertThat(((OAuth2AuthenticationException) e).getError().getErrorCode()).isEqualTo("unknown_issuer"));
    }

    @Test
    void doesNotContactIdentityProviderWhileBuildingManagerForIssuerWithoutJwksUri() {
        // Nothing listens on port 1, so a discovery call made while building the manager would fail resolve
        String issuer = "http://127.0.0.1:1/realms/tenant-b";
        when(tenantOidcConfigService.findByIssuerUri(issuer)).thenReturn(Optional.of(TenantOidcConfig.builder().id(2L).tenantId("tenant_b")
                .providerType(OidcFederationType.KEYCLOAK).issuerUri(issuer).clientId("fineract-client").clientSecret("enc-secret")
                .usernameClaim("preferred_username").scopes("openid,profile,email").enabled(true).build()));

        assertThat(resolver.resolve(requestWithBearerToken(issuer))).isNotNull();
    }

    private MockHttpServletRequest requestWithBearerToken(String issuer) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRequestURI("/api/v1/clients");
        JWTClaimsSet claims = new JWTClaimsSet.Builder().subject("user-123").issuer(issuer)
                .expirationTime(new Date(System.currentTimeMillis() + 3600_000)).build();
        request.addHeader("Authorization", "Bearer " + new PlainJWT(claims).serialize());
        return request;
    }

    private TenantOidcConfig keycloakConfig() {
        return TenantOidcConfig.builder().id(1L).tenantId("tenant_a").providerType(OidcFederationType.KEYCLOAK).issuerUri(ISSUER)
                .clientId("fineract-client").clientSecret("enc-secret").jwksUri(JWKS_URI).usernameClaim("preferred_username")
                .scopes("openid,profile,email").enabled(true).build();
    }

    static class FakeTicker extends Ticker {

        private long nanos;

        @Override
        public long read() {
            return nanos;
        }

        void advance(Duration duration) {
            nanos += duration.toNanos();
        }
    }
}
