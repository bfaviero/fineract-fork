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

import com.google.common.base.Ticker;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.nimbusds.jwt.JWTParser;
import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import org.apache.fineract.infrastructure.core.config.FineractProperties;
import org.apache.fineract.infrastructure.core.config.FineractProperties.FineractSecurityProperties.FineractSecurityOidcFederationProperties.OidcIssuerProperties;
import org.apache.fineract.infrastructure.core.domain.FineractPlatformTenant;
import org.apache.fineract.infrastructure.core.domain.TenantOidcConfig;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.infrastructure.security.converter.FineractOidcJwtAuthenticationConverter;
import org.apache.fineract.infrastructure.security.event.TenantOidcConfigChangedEvent;
import org.apache.fineract.infrastructure.security.service.TenantOidcConfigService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.event.EventListener;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.AuthenticationManagerResolver;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtAudienceValidator;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtIssuerValidator;
import org.springframework.security.oauth2.jwt.JwtTypeValidator;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.SupplierJwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationProvider;
import org.springframework.security.oauth2.server.resource.web.BearerTokenResolver;
import org.springframework.security.oauth2.server.resource.web.DefaultBearerTokenResolver;
import org.springframework.stereotype.Component;

/**
 * Resolves an {@link AuthenticationManager} per incoming request by matching the JWT {@code iss} claim against:
 * <ol>
 * <li>Per-tenant OIDC config stored in {@code m_tenant_oidc_config} (master DB, via
 * {@link TenantOidcConfigService}).</li>
 * <li>Static {@code issuers[]} list from {@code application.yml} — fallback for dev/CI environments.</li>
 * </ol>
 *
 * <p>
 * A token is accepted only in the tenant its issuer is bound to: the {@code tenantId} of the issuer's DB or YAML entry
 * or, for a YAML entry without one, the tenant named in the token's tenant claim. The tenant the request runs in (set
 * in {@link ThreadLocalContextUtil}, possibly from a header) must be that tenant.
 *
 * <p>
 * Built {@link AuthenticationManager} instances are cached in memory keyed by {@code issuerUri}. The cache entry is
 * invalidated via {@link #evictFromCache(String)} when the DB config changes in this instance, and expires after
 * {@link TenantOidcConfigService#CACHE_TIME_TO_LIVE} so that a change made through another instance applies here too.
 */
@Slf4j
@Component
@ConditionalOnProperty("fineract.security.oidc-federation.enabled")
public class DynamicJwtIssuerAuthenticationManagerResolver implements AuthenticationManagerResolver<HttpServletRequest> {

    private final TenantOidcConfigService tenantOidcConfigService;
    private final FineractOidcJwtAuthenticationConverter jwtConverter;
    private final FineractProperties fineractProperties;

    private final BearerTokenResolver bearerTokenResolver = new DefaultBearerTokenResolver();

    // RFC 9068 section 4: "at+jwt" or "application/at+jwt"
    private static final List<String> ACCEPTED_TOKEN_TYPES = List.of("JWT", "at+jwt", "application/at+jwt");

    // issuerUri → AuthenticationManager (cached after first build)
    private final Cache<String, AuthenticationManager> managerCache;

    @Autowired
    public DynamicJwtIssuerAuthenticationManagerResolver(TenantOidcConfigService tenantOidcConfigService,
            FineractOidcJwtAuthenticationConverter jwtConverter, FineractProperties fineractProperties) {
        this(tenantOidcConfigService, jwtConverter, fineractProperties, Ticker.systemTicker());
    }

    DynamicJwtIssuerAuthenticationManagerResolver(TenantOidcConfigService tenantOidcConfigService,
            FineractOidcJwtAuthenticationConverter jwtConverter, FineractProperties fineractProperties, Ticker ticker) {
        this.tenantOidcConfigService = tenantOidcConfigService;
        this.jwtConverter = jwtConverter;
        this.fineractProperties = fineractProperties;
        this.managerCache = CacheBuilder.newBuilder().ticker(ticker).expireAfterWrite(TenantOidcConfigService.CACHE_TIME_TO_LIVE).build();
    }

    @Override
    public AuthenticationManager resolve(HttpServletRequest request) {
        String issuer = extractIssuerUnchecked(request);
        if (issuer == null) {
            throw new OAuth2AuthenticationException(new OAuth2Error("missing_issuer", "Cannot determine JWT issuer from request", null));
        }
        // Guava counts asMap().computeIfAbsent hits as writes, which would stop busy issuers from expiring
        AuthenticationManager cached = managerCache.getIfPresent(issuer);
        if (cached != null) {
            return cached;
        }
        // Atomic on a miss so an eviction during the build waits for it and then removes its result
        return managerCache.asMap().computeIfAbsent(issuer, this::buildAuthenticationManager);
    }

    private AuthenticationManager buildAuthenticationManager(String issuerUri) {
        // Priority 1: DB-configured per-tenant IdP
        Optional<TenantOidcConfig> dbConfig = tenantOidcConfigService.findByIssuerUri(issuerUri);
        if (dbConfig.isPresent()) {
            log.debug("Building AuthenticationManager from DB config for issuer: {}", issuerUri);
            return buildFromDbConfig(dbConfig.get());
        }

        // Priority 2: YAML issuers[] static fallback
        List<OidcIssuerProperties> yamlIssuers = fineractProperties.getSecurity().getOidcFederation().getIssuers();
        if (yamlIssuers != null) {
            Optional<OidcIssuerProperties> yamlMatch = yamlIssuers.stream().filter(i -> issuerUri.equals(i.getIssuerUri())).findFirst();
            if (yamlMatch.isPresent()) {
                log.debug("Building AuthenticationManager from YAML config for issuer: {}", issuerUri);
                return buildFromYamlIssuer(yamlMatch.get());
            }
        }

        throw new OAuth2AuthenticationException(
                new OAuth2Error("unknown_issuer", "No OIDC configuration found for issuer: " + issuerUri, null));
    }

    private AuthenticationManager buildFromDbConfig(TenantOidcConfig config) {
        return authenticationManagerFor(config.getIssuerUri(), config.getJwksUri(), defaultAudience(), config.getTenantId());
    }

    private AuthenticationManager buildFromYamlIssuer(OidcIssuerProperties issuerProps) {
        String audience = issuerProps.getAudience() != null && !issuerProps.getAudience().isBlank() ? issuerProps.getAudience()
                : defaultAudience();
        return authenticationManagerFor(issuerProps.getIssuerUri(), issuerProps.getJwksUri(), audience, issuerProps.getTenantId());
    }

    private String defaultAudience() {
        return fineractProperties.getSecurity().getOidcFederation().getAudience();
    }

    private AuthenticationManager authenticationManagerFor(String issuerUri, String jwksUri, String audience, String issuerTenantId) {
        OAuth2TokenValidator<Jwt> validator = new DelegatingOAuth2TokenValidator<>(tokenValidator(issuerUri, audience),
                tenantValidator(issuerTenantId, fineractProperties.getSecurity().getOidcFederation().getTenantClaimName()));
        JwtDecoder decoder;
        if (jwksUri != null && !jwksUri.isBlank()) {
            NimbusJwtDecoder jwksDecoder = NimbusJwtDecoder.withJwkSetUri(jwksUri).build();
            jwksDecoder.setJwtValidator(validator);
            decoder = jwksDecoder;
        } else {
            // OIDC discovery is an HTTP call: defer it to the first token so it does not run under the cache's lock
            decoder = new SupplierJwtDecoder(() -> {
                NimbusJwtDecoder discoveredDecoder = NimbusJwtDecoder.withIssuerLocation(issuerUri).build();
                discoveredDecoder.setJwtValidator(validator);
                return discoveredDecoder;
            });
        }

        JwtAuthenticationProvider provider = new JwtAuthenticationProvider(decoder);
        provider.setJwtAuthenticationConverter(jwtConverter);
        return provider::authenticate;
    }

    /**
     * Spring Security's default validators with two changes: besides {@code JWT} (or no type at all) the JOSE header's
     * {@code typ} may be {@code at+jwt} or {@code application/at+jwt}, the type of an RFC 9068 access token; and with
     * an audience configured, the token must name it in its {@code aud} claim, so that a token issued for another
     * service is refused.
     */
    static OAuth2TokenValidator<Jwt> tokenValidator(String issuerUri, String audience) {
        JwtTypeValidator typeValidator = new JwtTypeValidator(ACCEPTED_TOKEN_TYPES);
        typeValidator.setAllowEmpty(true);
        List<OAuth2TokenValidator<Jwt>> validators = new ArrayList<>(List.of(new JwtIssuerValidator(issuerUri), typeValidator));
        if (audience != null && !audience.isBlank()) {
            validators.add(new JwtAudienceValidator(audience));
        }
        return JwtValidators.createDefaultWithValidators(validators);
    }

    /**
     * Requires the request's tenant to be the one the issuer is bound to: {@code issuerTenantId} when set, otherwise
     * the value of the token's {@code tenantClaimName} claim. A token that names no tenant this way is refused, so the
     * {@code Fineract-Platform-TenantId} header alone never decides which tenant a token is valid for.
     */
    static OAuth2TokenValidator<Jwt> tenantValidator(String issuerTenantId, String tenantClaimName) {
        return jwt -> {
            String boundTenant = issuerTenantId != null && !issuerTenantId.isBlank() ? issuerTenantId
                    : tenantClaimName != null && !tenantClaimName.isBlank() ? jwt.getClaimAsString(tenantClaimName) : null;
            FineractPlatformTenant requestTenant = ThreadLocalContextUtil.getTenant();
            if (boundTenant != null && requestTenant != null && boundTenant.equals(requestTenant.getTenantIdentifier())) {
                return OAuth2TokenValidatorResult.success();
            }
            return OAuth2TokenValidatorResult
                    .failure(new OAuth2Error(OAuth2ErrorCodes.INVALID_TOKEN, "The token is not valid for the requested tenant", null));
        };
    }

    private String extractIssuerUnchecked(HttpServletRequest request) {
        try {
            String token = bearerTokenResolver.resolve(request);
            if (token == null) {
                return null;
            }
            return (String) JWTParser.parse(token).getJWTClaimsSet().getClaim("iss");
        } catch (Exception e) {
            log.debug("Could not extract 'iss' claim from Bearer token", e);
            return null;
        }
    }

    /**
     * Removes a cached {@link AuthenticationManager} for the given issuer URI. Call this after updating or deleting a
     * {@code m_tenant_oidc_config} record so the next request rebuilds the decoder from the fresh DB state.
     */
    public void evictFromCache(String issuerUri) {
        managerCache.invalidate(issuerUri);
        log.info("Evicted AuthenticationManager cache for issuer: {}", issuerUri);
    }

    @EventListener
    public void onTenantOidcConfigChanged(TenantOidcConfigChangedEvent event) {
        if (event.oldIssuerUri() != null) {
            evictFromCache(event.oldIssuerUri());
        }
        if (event.newIssuerUri() != null) {
            evictFromCache(event.newIssuerUri());
        }
    }
}
