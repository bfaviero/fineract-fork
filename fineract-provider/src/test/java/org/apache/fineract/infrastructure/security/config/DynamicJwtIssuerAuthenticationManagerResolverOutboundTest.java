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
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.fineract.infrastructure.core.config.FineractProperties;
import org.apache.fineract.infrastructure.core.domain.TenantOidcConfig;
import org.apache.fineract.infrastructure.security.converter.FineractOidcJwtAuthenticationConverter;
import org.apache.fineract.infrastructure.security.domain.OidcFederationType;
import org.apache.fineract.infrastructure.security.service.TenantOidcConfigService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.oauth2.server.resource.authentication.BearerTokenAuthenticationToken;

/**
 * Checks which key set and discovery addresses the resolver fetches. A local HTTP server on the loopback address stands
 * in for an internal service and counts the requests it receives.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class DynamicJwtIssuerAuthenticationManagerResolverOutboundTest {

    private static final String DB_ISSUER = "https://idp.acme.example/realms/acme";
    private static final String YAML_ISSUER = "https://idp.operator.example/realms/main";

    @Mock
    private TenantOidcConfigService tenantOidcConfigService;
    @Mock
    private FineractOidcJwtAuthenticationConverter jwtConverter;

    private HttpServer internalService;
    private final AtomicInteger requests = new AtomicInteger();
    private String internalBaseUrl;
    private RSAKey signingKey;

    @BeforeEach
    void setUp() throws Exception {
        internalService = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        internalService.createContext("/", exchange -> {
            requests.incrementAndGet();
            byte[] body = "{\"keys\":[]}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        internalService.start();
        internalBaseUrl = "http://127.0.0.1:" + internalService.getAddress().getPort();
        signingKey = new RSAKeyGenerator(2048).keyID("test-key").generate();
        when(tenantOidcConfigService.findByIssuerUri(anyString())).thenReturn(Optional.empty());
    }

    @AfterEach
    void tearDown() {
        internalService.stop(0);
    }

    private DynamicJwtIssuerAuthenticationManagerResolver resolver(boolean allowPrivateAddresses) {
        Map<String, String> values = new HashMap<>();
        values.put("fineract.security.oidc-federation.enabled", "true");
        values.put("fineract.security.oidc-federation.allow-private-addresses", String.valueOf(allowPrivateAddresses));
        values.put("fineract.security.oidc-federation.issuers[0].issuer-uri", YAML_ISSUER);
        values.put("fineract.security.oidc-federation.issuers[0].tenant-id", "main");
        values.put("fineract.security.oidc-federation.issuers[0].jwks-uri", internalBaseUrl + "/operator/certs");
        FineractProperties properties = new Binder(new MapConfigurationPropertySource(values))
                .bind("fineract", Bindable.ofInstance(new FineractProperties())).get();
        return new DynamicJwtIssuerAuthenticationManagerResolver(tenantOidcConfigService, jwtConverter, properties);
    }

    private void saveDbConfig(String issuerUri, String jwksUri) {
        when(tenantOidcConfigService.findByIssuerUri(issuerUri)).thenReturn(Optional.of(TenantOidcConfig.builder().id(1L).tenantId("acme")
                .providerType(OidcFederationType.GENERIC).issuerUri(issuerUri).jwksUri(jwksUri).enabled(true).build()));
    }

    private void authenticate(DynamicJwtIssuerAuthenticationManagerResolver resolver, String issuer) throws Exception {
        SignedJWT jwt = new SignedJWT(
                new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(signingKey.getKeyID()).type(JOSEObjectType.JWT).build(),
                new JWTClaimsSet.Builder().issuer(issuer).subject("user").expirationTime(new Date(System.currentTimeMillis() + 300_000))
                        .build());
        jwt.sign(new RSASSASigner(signingKey));
        String token = jwt.serialize();
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer " + token);
        // The key is unknown to the server, so authentication fails either way; only the requests made are checked
        catchThrowable(() -> resolver.resolve(request).authenticate(new BearerTokenAuthenticationToken(token)));
    }

    @Test
    void jwksUriOfDbConfigOnInternalAddressIsNotFetched() throws Exception {
        saveDbConfig(DB_ISSUER, internalBaseUrl + "/acme/certs");

        authenticate(resolver(false), DB_ISSUER);

        assertThat(requests.get()).isZero();
    }

    @Test
    void issuerDiscoveryOfDbConfigOnInternalAddressIsNotFetched() throws Exception {
        String internalIssuer = internalBaseUrl + "/realms/acme";
        saveDbConfig(internalIssuer, null);

        authenticate(resolver(false), internalIssuer);

        assertThat(requests.get()).isZero();
    }

    @Test
    void jwksUriOfStaticIssuerConfiguredByTheOperatorIsStillFetched() throws Exception {
        authenticate(resolver(false), YAML_ISSUER);

        assertThat(requests.get()).isPositive();
    }

    @Test
    void jwksUriOfDbConfigOnInternalAddressIsFetchedWhenTheOperatorAllowsIt() throws Exception {
        saveDbConfig(DB_ISSUER, internalBaseUrl + "/acme/certs");

        authenticate(resolver(true), DB_ISSUER);

        assertThat(requests.get()).isPositive();
    }
}
