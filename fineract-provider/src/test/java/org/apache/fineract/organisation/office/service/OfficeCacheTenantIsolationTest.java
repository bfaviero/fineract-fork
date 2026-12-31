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
package org.apache.fineract.organisation.office.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.querydsl.sql.Configuration;
import com.querydsl.sql.PostgreSQLTemplates;
import com.querydsl.sql.SQLQueryFactory;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.fineract.infrastructure.core.domain.FineractPlatformTenant;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.infrastructure.entityaccess.service.FineractEntityAccessReadServiceImpl;
import org.apache.fineract.infrastructure.security.service.InputValidator;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.organisation.office.data.OfficeData;
import org.apache.fineract.organisation.office.data.OfficeUpdateRequest;
import org.apache.fineract.organisation.office.domain.Office;
import org.apache.fineract.organisation.office.domain.OfficeRepositoryWrapper;
import org.apache.fineract.useradministration.domain.AppUser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.mockito.invocation.InvocationOnMock;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

/**
 * Runs the office read and write services through Spring's caching proxies, so the real {@code @Cacheable} and
 * {@code @CacheEvict} keys are evaluated, and checks that the office caches keep tenants apart even when one tenant's
 * identifier plus a cache argument spells another tenant's identifier plus a different argument.
 */
class OfficeCacheTenantIsolationTest {

    private AnnotationConfigApplicationContext spring;
    private OfficeReadPlatformService readService;
    private OfficeWriteService writeService;
    private JdbcTemplate jdbcTemplate;
    private Connection connection;
    private Office userOffice;

    @org.springframework.context.annotation.Configuration
    @EnableCaching
    static class CachingConfig {

        @Bean
        CacheManager cacheManager() {
            return new ConcurrentMapCacheManager("offices", "officesForDropdown", "officesById",
                    FineractEntityAccessReadServiceImpl.OFFICE_ENTITY_ACCESS_CACHE_NAME);
        }

        @Bean
        JdbcTemplate jdbcTemplate() {
            return mock(JdbcTemplate.class);
        }

        @Bean
        Connection connection() {
            return mock(Connection.class);
        }

        @Bean
        PlatformSecurityContext platformSecurityContext() {
            return mock(PlatformSecurityContext.class);
        }

        @Bean
        OfficeRepositoryWrapper officeRepositoryWrapper() {
            return mock(OfficeRepositoryWrapper.class);
        }

        @Bean
        OfficeReadPlatformService officeReadPlatformService(final JdbcTemplate jdbcTemplate, final PlatformSecurityContext context,
                final Connection connection) {
            return new OfficeReadPlatformServiceImpl(jdbcTemplate, null, context, null, mock(InputValidator.class), null, null,
                    new SQLQueryFactory(new Configuration(PostgreSQLTemplates.builder().build()), () -> connection));
        }

        @Bean
        OfficeWriteService officeWriteService(final PlatformSecurityContext context, final OfficeRepositoryWrapper repository) {
            return new OfficeWriteServiceImpl(context, repository);
        }
    }

    @BeforeEach
    void setUp() throws SQLException {
        spring = new AnnotationConfigApplicationContext(CachingConfig.class);
        readService = spring.getBean(OfficeReadPlatformService.class);
        writeService = spring.getBean(OfficeWriteService.class);
        jdbcTemplate = spring.getBean(JdbcTemplate.class);
        connection = spring.getBean(Connection.class);

        final AppUser currentUser = mock(AppUser.class);
        userOffice = mock(Office.class);
        when(spring.getBean(PlatformSecurityContext.class).authenticatedUser()).thenReturn(currentUser);
        when(currentUser.getOffice()).thenReturn(userOffice);
        when(userOffice.getId()).thenReturn(1L);
        when(userOffice.getHierarchy()).thenReturn(".");

        final OfficeRepositoryWrapper repository = spring.getBean(OfficeRepositoryWrapper.class);
        when(repository.findOfficeHierarchy(1L)).thenReturn(userOffice);
        when(userOffice.doesNotHaveAnOfficeInHierarchyWithId(any())).thenReturn(false);
        when(userOffice.identifiedBy(any())).thenReturn(true);

        when(jdbcTemplate.queryForObject(anyString(), any(RowMapper.class), any(Object[].class)))
                .thenAnswer(invocation -> office(firstQueryArgument(invocation)));
        when(jdbcTemplate.query(anyString(), any(RowMapper.class), any(Object[].class)))
                .thenAnswer(invocation -> List.of(OfficeData.dropdown(1L, tenant(), tenant())));
        when(connection.prepareStatement(anyString())).thenAnswer(invocation -> {
            final PreparedStatement statement = mock(PreparedStatement.class);
            final String tenant = tenant();
            when(statement.executeQuery()).thenAnswer(query -> singleOfficeRow(tenant));
            return statement;
        });
    }

    @AfterEach
    void tearDown() {
        ThreadLocalContextUtil.reset();
        spring.close();
    }

    @Test
    void officeByIdIsNotServedFromAnotherTenantsCacheEntry() {
        asTenant("bank1");
        assertThat(readService.retrieveOffice(23L).getName()).isEqualTo("bank1 office 23");

        asTenant("bank12");
        assertThat(readService.retrieveOffice(3L).getName()).isEqualTo("bank12 office 3");

        verify(jdbcTemplate, times(2)).queryForObject(anyString(), any(RowMapper.class), any(Object[].class));
    }

    @Test
    void officeDropdownIsNotServedFromAnotherTenantsCacheEntry() {
        asTenant("t");
        when(userOffice.getHierarchy()).thenReturn(".1.");
        assertThat(readService.retrieveAllOfficesForDropdown()).extracting(OfficeData::getName).containsExactly("t");

        asTenant("t.1");
        when(userOffice.getHierarchy()).thenReturn(".");
        assertThat(readService.retrieveAllOfficesForDropdown()).extracting(OfficeData::getName).containsExactly("t.1");
    }

    @Test
    void officeListIsNotServedFromAnotherTenantsCacheEntry() throws SQLException {
        asTenant("t");
        when(userOffice.getHierarchy()).thenReturn(".1.");
        assertThat(readService.retrieveAllOffices(false, null)).extracting(OfficeData::getName).containsExactly("t");

        asTenant("t.1");
        when(userOffice.getHierarchy()).thenReturn(".");
        assertThat(readService.retrieveAllOffices(false, null)).extracting(OfficeData::getName).containsExactly("t.1");
    }

    @Test
    void updatingAnOfficeDoesNotEvictAnotherTenantsOfficeById() {
        asTenant("bank1");
        readService.retrieveOffice(23L);

        asTenant("bank12");
        writeService.updateOffice(OfficeUpdateRequest.builder().id(3L).build());

        asTenant("bank1");
        assertThat(readService.retrieveOffice(23L).getName()).isEqualTo("bank1 office 23");
        verify(jdbcTemplate, times(1)).queryForObject(anyString(), any(RowMapper.class), any(Object[].class));
    }

    @Test
    void updatingAnOfficeEvictsTheSameTenantsCachedOffices() throws SQLException {
        asTenant("bank1");
        readService.retrieveOffice(23L);
        readService.retrieveAllOfficesForDropdown();
        readService.retrieveAllOffices(false, null);

        writeService.updateOffice(OfficeUpdateRequest.builder().id(23L).build());

        readService.retrieveOffice(23L);
        readService.retrieveAllOfficesForDropdown();
        readService.retrieveAllOffices(false, null);
        verify(jdbcTemplate, times(2)).queryForObject(anyString(), any(RowMapper.class), any(Object[].class));
        verify(jdbcTemplate, times(2)).query(anyString(), any(RowMapper.class), any(Object[].class));
        verify(connection, times(2)).prepareStatement(anyString());
    }

    @Test
    void repeatedReadsInTheSameTenantAreServedFromTheCache() throws SQLException {
        asTenant("bank1");
        readService.retrieveOffice(23L);
        readService.retrieveOffice(23L);
        readService.retrieveAllOfficesForDropdown();
        readService.retrieveAllOfficesForDropdown();
        readService.retrieveAllOffices(false, null);
        readService.retrieveAllOffices(false, null);

        verify(jdbcTemplate, times(1)).queryForObject(anyString(), any(RowMapper.class), any(Object[].class));
        verify(jdbcTemplate, times(1)).query(anyString(), any(RowMapper.class), any(Object[].class));
        verify(connection, times(1)).prepareStatement(anyString());
    }

    private static void asTenant(final String identifier) {
        ThreadLocalContextUtil.setTenant(new FineractPlatformTenant(1L, identifier, identifier, "UTC", null));
    }

    private static String tenant() {
        return ThreadLocalContextUtil.getTenant().getTenantIdentifier();
    }

    private static OfficeData office(final Long id) {
        return new OfficeData(id, tenant() + " office " + id, null, null, null, null, null, null, null);
    }

    private static Long firstQueryArgument(final InvocationOnMock invocation) {
        final Object argument = invocation.getArguments()[2];
        return (Long) (argument instanceof Object[] array ? array[0] : argument);
    }

    private static ResultSet singleOfficeRow(final String name) {
        // columns: id, name, nameDecorated, externalId, openingDate, hierarchy, parent id, parent name
        final Object[] row = { 1L, name, name, null, null, ".", null, null };
        final AtomicInteger current = new AtomicInteger(-1);
        final AtomicInteger lastColumn = new AtomicInteger();
        return mock(ResultSet.class, invocation -> {
            final String method = invocation.getMethod().getName();
            if ("next".equals(method)) {
                return current.incrementAndGet() < 1;
            }
            if ("wasNull".equals(method)) {
                return row[lastColumn.get() - 1] == null;
            }
            if (method.startsWith("get") && invocation.getArguments().length > 0 && invocation.getArgument(0) instanceof Integer column) {
                lastColumn.set(column);
                final Object value = row[column - 1];
                return value == null ? Mockito.RETURNS_DEFAULTS.answer(invocation) : value;
            }
            return Mockito.RETURNS_DEFAULTS.answer(invocation);
        });
    }
}
