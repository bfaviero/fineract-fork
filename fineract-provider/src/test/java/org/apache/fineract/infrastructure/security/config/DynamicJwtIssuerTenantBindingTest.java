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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import org.apache.fineract.infrastructure.core.config.FineractProperties;
import org.apache.fineract.infrastructure.core.config.FineractProperties.FineractSecurityProperties.FineractSecurityOidcFederationProperties;
import org.apache.fineract.infrastructure.core.config.FineractProperties.FineractSecurityProperties.FineractSecurityOidcFederationProperties.OidcIssuerProperties;
import org.apache.fineract.infrastructure.core.domain.FineractPlatformTenant;
import org.apache.fineract.infrastructure.core.domain.TenantOidcConfig;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.infrastructure.security.converter.FineractOidcJwtAuthenticationConverter;
import org.apache.fineract.infrastructure.security.data.FineractJwtAuthenticationToken;
import org.apache.fineract.infrastructure.security.domain.OidcFederationType;
import org.apache.fineract.infrastructure.security.service.TenantOidcConfigService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.oauth2.server.resource.authentication.BearerTokenAuthenticationToken;

/**
 * A token is accepted only in the tenant its issuer is bound to: the tenantId of the issuer's per-tenant (DB) or YAML
 * configuration, or, for a YAML issuer without a tenantId, the tenant named in the signed token's tenant claim. The
 * tenant chosen by the {@code Fineract-Platform-TenantId} header must not be enough on its own.
 *
 * <p>
 * Tokens are signed with a key served from a local JWK set, so the whole decoder of the resolved
 * {@link org.springframework.security.authentication.AuthenticationManager} runs.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class DynamicJwtIssuerTenantBindingTest {

    private static final String ISSUER = "https://idp.example.com/realms/shared";
    private static final String TENANT_CLAIM = "fineract_tenant";

    private static RSAKey signingKey;
    private static HttpServer jwksServer;
    private static String jwksUri;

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

    private DynamicJwtIssuerAuthenticationManagerResolver resolver;

    @BeforeAll
    static void startJwksServer() throws Exception {
        signingKey = new RSAKeyGenerator(2048).keyID("test-key").generate();
        byte[] jwks = new JWKSet(signingKey.toPublicJWK()).toString().getBytes(StandardCharsets.UTF_8);
        jwksServer = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        jwksServer.createContext("/jwks", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, jwks.length);
            try (OutputStream body = exchange.getResponseBody()) {
                body.write(jwks);
            }
        });
        jwksServer.start();
        jwksUri = "http://127.0.0.1:" + jwksServer.getAddress().getPort() + "/jwks";
    }

    @AfterAll
    static void stopJwksServer() {
        jwksServer.stop(0);
    }

    @BeforeEach
    void setUp() {
        when(fineractProperties.getSecurity()).thenReturn(securityProps);
        when(securityProps.getOidcFederation()).thenReturn(oidcProps);
        when(oidcProps.getIssuers()).thenReturn(List.of());
        when(oidcProps.getTenantClaimName()).thenReturn(TENANT_CLAIM);
        when(oidcProps.getAudience()).thenReturn("");
        when(tenantOidcConfigService.findByIssuerUri(any())).thenReturn(Optional.empty());
        when(jwtConverter.convert(any())).thenReturn(Mockito.mock(FineractJwtAuthenticationToken.class));

        resolver = new DynamicJwtIssuerAuthenticationManagerResolver(tenantOidcConfigService, jwtConverter, fineractProperties);
    }

    @AfterEach
    void tearDown() {
        ThreadLocalContextUtil.reset();
    }

    // YAML issuer without a tenantId

    @Test
    void rejectsTokenWithoutTenantClaimFromYamlIssuerWithoutTenantId() {
        yamlIssuer(null);
        runningInTenant("globex"); // chosen by the Fineract-Platform-TenantId header

        assertRejected(signedToken(null));
    }

    @Test
    void rejectsTokenWhoseTenantClaimNamesAnotherTenantFromYamlIssuerWithoutTenantId() {
        yamlIssuer(null);
        runningInTenant("globex");

        assertRejected(signedToken("acme"));
    }

    @Test
    void acceptsTokenWhoseTenantClaimNamesTheRequestTenantFromYamlIssuerWithoutTenantId() {
        yamlIssuer(null);
        runningInTenant("acme");

        assertAccepted(signedToken("acme"));
    }

    // YAML issuer with a tenantId

    @Test
    void rejectsTokenFromYamlIssuerBoundToAnotherTenant() {
        yamlIssuer("acme");
        runningInTenant("globex");

        assertRejected(signedToken(null));
    }

    @Test
    void acceptsTokenFromYamlIssuerBoundToTheRequestTenant() {
        yamlIssuer("acme");
        runningInTenant("acme");

        assertAccepted(signedToken(null));
    }

    // Issuer configured per tenant in m_tenant_oidc_config

    @Test
    void rejectsTokenFromDbIssuerBoundToAnotherTenant() {
        dbIssuer("acme");
        runningInTenant("globex");

        assertRejected(signedToken(null));
    }

    @Test
    void acceptsTokenFromDbIssuerBoundToTheRequestTenant() {
        dbIssuer("acme");
        runningInTenant("acme");

        assertAccepted(signedToken(null));
    }

    // No tenant resolved for the request

    @Test
    void rejectsTokenWhenNoTenantIsSetForTheRequest() {
        yamlIssuer("acme");

        assertRejected(signedToken(null));
    }

    private void assertRejected(String token) {
        assertThatThrownBy(() -> authenticate(token)).isInstanceOf(AuthenticationException.class);
    }

    private void assertAccepted(String token) {
        assertThat(authenticate(token)).isNotNull();
    }

    private Authentication authenticate(String token) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRequestURI("/api/v1/clients");
        request.addHeader("Authorization", "Bearer " + token);
        return resolver.resolve(request).authenticate(new BearerTokenAuthenticationToken(token));
    }

    private void yamlIssuer(String tenantId) {
        OidcIssuerProperties issuer = new OidcIssuerProperties();
        issuer.setIssuerUri(ISSUER);
        issuer.setTenantId(tenantId);
        issuer.setJwksUri(jwksUri);
        when(oidcProps.getIssuers()).thenReturn(List.of(issuer));
    }

    private void dbIssuer(String tenantId) {
        TenantOidcConfig config = TenantOidcConfig.builder().id(1L).tenantId(tenantId).providerType(OidcFederationType.KEYCLOAK)
                .issuerUri(ISSUER).clientId("fineract-client").jwksUri(jwksUri).enabled(true).build();
        when(tenantOidcConfigService.findByIssuerUri(ISSUER)).thenReturn(Optional.of(config));
    }

    private static void runningInTenant(String tenantIdentifier) {
        ThreadLocalContextUtil.setTenant(new FineractPlatformTenant(1L, tenantIdentifier, tenantIdentifier, "UTC", null));
    }

    private static String signedToken(String tenantClaim) {
        try {
            JWTClaimsSet.Builder claims = new JWTClaimsSet.Builder().issuer(ISSUER).subject("jdoe").claim("preferred_username", "jdoe")
                    .issueTime(new Date()).expirationTime(new Date(System.currentTimeMillis() + 300_000));
            if (tenantClaim != null) {
                claims.claim(TENANT_CLAIM, tenantClaim);
            }
            SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(signingKey.getKeyID()).build(), claims.build());
            jwt.sign(new RSASSASigner(signingKey));
            return jwt.serialize();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
