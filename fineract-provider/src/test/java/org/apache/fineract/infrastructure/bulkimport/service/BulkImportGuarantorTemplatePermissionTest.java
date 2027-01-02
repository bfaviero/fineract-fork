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
package org.apache.fineract.infrastructure.bulkimport.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEFAULTS;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import jakarta.ws.rs.core.Response;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import org.apache.fineract.accounting.glaccount.service.GLAccountReadPlatformService;
import org.apache.fineract.infrastructure.bulkimport.data.GlobalEntityType;
import org.apache.fineract.infrastructure.bulkimport.data.LookupMode;
import org.apache.fineract.infrastructure.bulkimport.importhandler.client.ClientDatatableImportService;
import org.apache.fineract.infrastructure.businessdate.domain.BusinessDateType;
import org.apache.fineract.infrastructure.codes.service.CodeValueReadPlatformService;
import org.apache.fineract.infrastructure.core.domain.ActionContext;
import org.apache.fineract.infrastructure.core.domain.FineractPlatformTenant;
import org.apache.fineract.infrastructure.core.service.Page;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.infrastructure.security.exception.NoAuthorizationException;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.organisation.monetary.service.CurrencyReadPlatformService;
import org.apache.fineract.organisation.office.service.OfficeReadPlatformService;
import org.apache.fineract.organisation.staff.service.StaffReadService;
import org.apache.fineract.portfolio.charge.service.ChargeReadService;
import org.apache.fineract.portfolio.client.service.ClientReadPlatformService;
import org.apache.fineract.portfolio.fund.service.FundReadPlatformService;
import org.apache.fineract.portfolio.group.service.CenterReadPlatformService;
import org.apache.fineract.portfolio.group.service.GroupReadPlatformService;
import org.apache.fineract.portfolio.loanaccount.service.LoanReadPlatformService;
import org.apache.fineract.portfolio.loanproduct.service.LoanProductReadPlatformService;
import org.apache.fineract.portfolio.paymenttype.service.PaymentTypeReadService;
import org.apache.fineract.portfolio.products.service.ShareProductReadPlatformService;
import org.apache.fineract.portfolio.savings.service.DepositProductReadPlatformService;
import org.apache.fineract.portfolio.savings.service.SavingsAccountReadPlatformService;
import org.apache.fineract.portfolio.savings.service.SavingsProductReadPlatformService;
import org.apache.fineract.useradministration.domain.AppUser;
import org.apache.fineract.useradministration.service.RoleReadPlatformService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

// The guarantor template lists every client, loan account and savings account, so downloading it must require read
// permission on each of them, not only on offices and staff.
class BulkImportGuarantorTemplatePermissionTest {

    private static final String DATE_FORMAT = "dd MMMM yyyy";

    private final PlatformSecurityContext context = mock(PlatformSecurityContext.class);
    private final AppUser appUser = mock(AppUser.class);
    private final ClientReadPlatformService clientReadPlatformService = readService(ClientReadPlatformService.class);
    private final LoanReadPlatformService loanReadPlatformService = readService(LoanReadPlatformService.class);
    private final SavingsAccountReadPlatformService savingsAccountReadPlatformService = readService(
            SavingsAccountReadPlatformService.class);
    private final BulkImportWorkbookPopulatorServiceImpl service = new BulkImportWorkbookPopulatorServiceImpl(context,
            readService(OfficeReadPlatformService.class), readService(StaffReadService.class), clientReadPlatformService,
            readService(CenterReadPlatformService.class), readService(GroupReadPlatformService.class),
            readService(FundReadPlatformService.class), readService(PaymentTypeReadService.class),
            readService(LoanProductReadPlatformService.class), readService(CurrencyReadPlatformService.class), loanReadPlatformService,
            readService(GLAccountReadPlatformService.class), savingsAccountReadPlatformService,
            readService(CodeValueReadPlatformService.class), readService(SavingsProductReadPlatformService.class),
            readService(ShareProductReadPlatformService.class), readService(ChargeReadService.class),
            readService(DepositProductReadPlatformService.class), readService(RoleReadPlatformService.class),
            readService(ClientDatatableImportService.class));

    // Every read service answers with no data. The populators sort what they get, so the lists must be mutable.
    private static <T> T readService(final Class<T> type) {
        return mock(type, invocation -> invocation.getMethod().getReturnType() == Page.class ? new Page<>(new ArrayList<>(), 0)
                : RETURNS_DEFAULTS.answer(invocation));
    }

    @BeforeEach
    void setUp() {
        ThreadLocalContextUtil.setTenant(new FineractPlatformTenant(1L, "default", "Default", "Asia/Kolkata", null));
        ThreadLocalContextUtil.setActionContext(ActionContext.DEFAULT);
        ThreadLocalContextUtil
                .setBusinessDates(new HashMap<>(Map.of(BusinessDateType.BUSINESS_DATE, LocalDate.now(ZoneId.systemDefault()))));
        when(context.authenticatedUser()).thenReturn(appUser);
    }

    @AfterEach
    void tearDown() {
        ThreadLocalContextUtil.reset();
    }

    @ParameterizedTest
    @ValueSource(strings = { "CLIENT", "LOAN", "SAVINGSACCOUNT" })
    void guarantorTemplateIsRefusedWithoutReadPermissionOnTheDataItLists(final String missingPermission) {
        doThrow(new NoAuthorizationException("User has no authority to: READ_" + missingPermission)).when(appUser)
                .validateHasReadPermission(missingPermission);

        assertThrows(NoAuthorizationException.class,
                () -> service.getTemplate(GlobalEntityType.GUARANTORS.toString(), null, null, DATE_FORMAT, LookupMode.INCLUDE));

        verify(clientReadPlatformService, never()).retrieveAll(any());
        verify(loanReadPlatformService, never()).retrieveAll(any());
        verify(savingsAccountReadPlatformService, never()).retrieveAll(any());
    }

    @Test
    void guarantorTemplateStillDownloadsWithAllReadPermissions() {
        Response response = service.getTemplate(GlobalEntityType.GUARANTORS.toString(), null, null, DATE_FORMAT, LookupMode.INCLUDE);

        assertEquals(200, response.getStatus());
        verify(appUser).validateHasReadPermission("OFFICE");
        verify(appUser).validateHasReadPermission("STAFF");
        verify(appUser).validateHasReadPermission("CLIENT");
        verify(appUser).validateHasReadPermission("LOAN");
        verify(appUser).validateHasReadPermission("SAVINGSACCOUNT");
    }
}
