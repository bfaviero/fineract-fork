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
package org.apache.fineract.infrastructure.security.service;

import com.google.common.base.Ticker;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import java.time.Duration;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import org.apache.fineract.infrastructure.core.domain.TenantOidcConfig;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * Manages per-tenant OIDC configurations stored in the master database. Maintains an in-process cache keyed by
 * issuerUri to avoid a DB round-trip on every JWT validation. The cache is invalidated on save/delete in this instance;
 * entries also expire after {@link #CACHE_TIME_TO_LIVE}, so a change made through another instance applies here within
 * that time.
 */
@Slf4j
@Service
public class TenantOidcConfigService {

    public static final Duration CACHE_TIME_TO_LIVE = Duration.ofMinutes(1);

    private final TenantOidcConfigRepository repository;
    private final PasswordEncryptor passwordEncryptor;

    // In-process cache: issuerUri → config.
    private final Cache<String, TenantOidcConfig> issuerCache;

    @Autowired
    public TenantOidcConfigService(TenantOidcConfigRepository repository, PasswordEncryptor passwordEncryptor) {
        this(repository, passwordEncryptor, Ticker.systemTicker());
    }

    TenantOidcConfigService(TenantOidcConfigRepository repository, PasswordEncryptor passwordEncryptor, Ticker ticker) {
        this.repository = repository;
        this.passwordEncryptor = passwordEncryptor;
        this.issuerCache = CacheBuilder.newBuilder().ticker(ticker).expireAfterWrite(CACHE_TIME_TO_LIVE).build();
    }

    public Optional<TenantOidcConfig> findByIssuerUri(String issuerUri) {
        TenantOidcConfig cached = issuerCache.getIfPresent(issuerUri);
        if (cached != null) {
            return Optional.of(cached);
        }
        Optional<TenantOidcConfig> fromDb = repository.findByIssuerUri(issuerUri);
        fromDb.ifPresent(config -> issuerCache.put(issuerUri, config));
        return fromDb;
    }

    public Optional<TenantOidcConfig> findByTenantId(String tenantId) {
        return repository.findByTenantId(tenantId);
    }

    /**
     * Persists a new or updated OIDC config. Encrypts clientSecret before storing. Invalidates the issuer cache entry
     * so the next request fetches the updated config.
     */
    public TenantOidcConfig save(TenantOidcConfig config) {
        if (config.getClientSecret() != null && !config.getClientSecret().isBlank()) {
            config.setClientSecret(passwordEncryptor.encrypt(config.getClientSecret()));
        }
        TenantOidcConfig saved = repository.save(config);
        issuerCache.invalidate(saved.getIssuerUri());
        log.info("Saved OIDC config for tenant: {} (issuer: {})", saved.getTenantId(), saved.getIssuerUri());
        return saved;
    }

    /**
     * Returns the decrypted clientSecret for internal use (e.g., building an OAuth2 client). Never expose this value in
     * API responses.
     */
    public String decryptClientSecret(TenantOidcConfig config) {
        if (config.getClientSecret() == null || config.getClientSecret().isBlank()) {
            return null;
        }
        return passwordEncryptor.decrypt(config.getClientSecret());
    }

    public void deleteByTenantId(String tenantId) {
        repository.findByTenantId(tenantId).ifPresent(config -> {
            issuerCache.invalidate(config.getIssuerUri());
            repository.deleteByTenantId(tenantId);
            log.info("Deleted OIDC config for tenant: {}", tenantId);
        });
    }

    public void evictIssuer(String issuerUri) {
        if (issuerUri != null) {
            issuerCache.invalidate(issuerUri);
        }
    }

    /** Removes all cached entries — useful after bulk changes or on application events. */
    public void evictAll() {
        issuerCache.invalidateAll();
    }
}
