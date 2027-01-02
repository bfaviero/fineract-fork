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
package org.apache.fineract.commands.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.fineract.commands.data.AuditSearchData;
import org.apache.fineract.commands.service.AuditReadPlatformService;
import org.apache.fineract.commands.service.PortfolioCommandSourceWritePlatformService;
import org.apache.fineract.infrastructure.businessdate.domain.BusinessDateType;
import org.apache.fineract.infrastructure.core.api.ApiRequestParameterHelper;
import org.apache.fineract.infrastructure.core.domain.FineractPlatformTenant;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.infrastructure.security.exception.NoAuthorizationException;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.useradministration.domain.AppUser;
import org.apache.fineract.useradministration.domain.Permission;
import org.apache.fineract.useradministration.domain.Role;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.security.core.userdetails.User;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class MakercheckersApiResourceTest {

    private static final AuditSearchData TEMPLATE = new AuditSearchData(List.of(), List.of(), List.of(), null);

    @Mock
    private AuditReadPlatformService readPlatformService;
    @Mock
    private ApiRequestParameterHelper apiRequestParameterHelper;
    @Mock
    private PortfolioCommandSourceWritePlatformService writePlatformService;
    @Mock
    private PlatformSecurityContext context;

    @InjectMocks
    private MakercheckersApiResource resource;

    @BeforeEach
    void setUp() {
        ThreadLocalContextUtil.setTenant(new FineractPlatformTenant(1L, "default", "Default", "UTC", null));
        ThreadLocalContextUtil.setBusinessDates(new HashMap<>(Map.of(BusinessDateType.BUSINESS_DATE, LocalDate.of(2026, 12, 30))));
    }

    @AfterEach
    void tearDown() {
        ThreadLocalContextUtil.reset();
    }

    @Test
    void searchTemplateIsRefusedToUserWithoutPermissions() {
        when(context.authenticatedUser()).thenReturn(appUserWith());

        assertThatThrownBy(() -> resource.retrieveAuditSearchTemplate()).isInstanceOf(NoAuthorizationException.class);
        verifyNoInteractions(readPlatformService);
    }

    @Test
    void searchTemplateIsRefusedToUserWithoutCheckerOrUserReadPermission() {
        when(context.authenticatedUser()).thenReturn(appUserWith(new Permission("portfolio", "CLIENT", "READ"),
                new Permission("portfolio", "CLIENT", "CREATE"), new Permission("special", "AUDIT", "READ")));

        assertThatThrownBy(() -> resource.retrieveAuditSearchTemplate()).isInstanceOf(NoAuthorizationException.class);
        verifyNoInteractions(readPlatformService);
    }

    @Test
    void searchTemplateIsReturnedToCheckerOfOneAction() {
        assertTemplateReturnedTo(appUserWith(new Permission("portfolio", "CLIENT_CHECKER", "CREATE")));
    }

    @Test
    void searchTemplateIsReturnedToCheckerSuperUser() {
        assertTemplateReturnedTo(appUserWith(new Permission("special", "USER", "CHECKER_SUPER")));
    }

    @Test
    void searchTemplateIsReturnedToUserWhoCanReadUsers() {
        assertTemplateReturnedTo(appUserWith(new Permission("administration", "USER", "READ")));
    }

    @Test
    void searchTemplateIsReturnedToUserWithAllFunctionsRead() {
        assertTemplateReturnedTo(appUserWith(new Permission("special", "FUNCTIONS_READ", "ALL")));
    }

    @Test
    void searchTemplateIsReturnedToUserWithAllFunctions() {
        assertTemplateReturnedTo(appUserWith(new Permission("special", "FUNCTIONS", "ALL")));
    }

    private void assertTemplateReturnedTo(final AppUser user) {
        when(context.authenticatedUser()).thenReturn(user);
        when(readPlatformService.retrieveSearchTemplate("makerchecker")).thenReturn(TEMPLATE);

        assertThat(resource.retrieveAuditSearchTemplate()).isSameAs(TEMPLATE);
    }

    private static AppUser appUserWith(final Permission... permissions) {
        final Role role = new Role("test-role", "test role");
        for (final Permission permission : permissions) {
            role.updatePermission(permission, true);
        }
        final User springUser = new User("checker", "pass", List.of());
        return new AppUser(null, springUser, new HashSet<>(Set.of(role)), "checker@example.org", "Test", "User", null, false, false);
    }
}
