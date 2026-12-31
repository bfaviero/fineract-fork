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
package org.apache.fineract.portfolio.client.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import org.apache.fineract.infrastructure.businessdate.domain.BusinessDateType;
import org.apache.fineract.infrastructure.configuration.domain.ConfigurationDomainService;
import org.apache.fineract.infrastructure.core.api.JsonCommand;
import org.apache.fineract.infrastructure.core.exception.GeneralPlatformDomainRuleException;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.infrastructure.security.service.PlatformSecurityContext;
import org.apache.fineract.organisation.holiday.domain.HolidayRepositoryWrapper;
import org.apache.fineract.organisation.monetary.domain.ApplicationCurrencyRepositoryWrapper;
import org.apache.fineract.organisation.monetary.domain.MonetaryCurrency;
import org.apache.fineract.organisation.monetary.domain.MoneyHelper;
import org.apache.fineract.organisation.office.domain.Office;
import org.apache.fineract.organisation.workingdays.domain.WorkingDaysRepositoryWrapper;
import org.apache.fineract.portfolio.client.api.ClientApiConstants;
import org.apache.fineract.portfolio.client.contract.ClientChargeDefinitionData;
import org.apache.fineract.portfolio.client.contract.ClientChargeReadService;
import org.apache.fineract.portfolio.client.contract.ClientJournalEntryWriteService;
import org.apache.fineract.portfolio.client.data.ClientChargeDataValidator;
import org.apache.fineract.portfolio.client.domain.Client;
import org.apache.fineract.portfolio.client.domain.ClientCharge;
import org.apache.fineract.portfolio.client.domain.ClientChargeRepositoryWrapper;
import org.apache.fineract.portfolio.client.domain.ClientRepositoryWrapper;
import org.apache.fineract.portfolio.client.domain.ClientTransaction;
import org.apache.fineract.portfolio.client.domain.ClientTransactionRepository;
import org.apache.fineract.portfolio.group.domain.Group;
import org.apache.fineract.portfolio.paymentdetail.service.PaymentDetailWritePlatformService;
import org.apache.fineract.portfolio.savings.DepositAccountType;
import org.apache.fineract.portfolio.savings.domain.SavingsAccount;
import org.apache.fineract.portfolio.savings.domain.SavingsAccountAssembler;
import org.apache.fineract.portfolio.savings.domain.SavingsAccountTransaction;
import org.apache.fineract.portfolio.savings.domain.SavingsAccountTransactionRepository;
import org.apache.fineract.portfolio.savings.service.ClientChargeSavingsFundingServiceImpl;
import org.apache.fineract.portfolio.savings.service.SavingsAccountDomainService;
import org.apache.fineract.portfolio.savings.service.SavingsAccountWritePlatformService;
import org.apache.fineract.useradministration.domain.AppUser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * Pays a client charge from savings through the real funding service and checks who owns the funding account.
 */
class ClientChargeSavingsOwnershipTest {

    private static final Long CLIENT_ID = 7L;
    private static final Long OTHER_CLIENT_ID = 8L;
    private static final Long CHARGE_ID = 99L;
    private static final Long SAVINGS_ID = 10L;
    private static final Long OFFICE_ID = 1L;
    private static final LocalDate DATE = LocalDate.of(2026, 11, 5);

    private MockedStatic<MoneyHelper> moneyHelper;
    private SavingsAccountAssembler assembler;
    private SavingsAccountDomainService savingsDomain;
    private ClientTransactionRepository clientTransactionRepository;
    private ClientChargeWritePlatformServiceImpl underTest;
    private JsonCommand command;
    private SavingsAccount savings;

    @BeforeEach
    void setUp() {
        moneyHelper = Mockito.mockStatic(MoneyHelper.class);
        moneyHelper.when(MoneyHelper::getRoundingMode).thenReturn(RoundingMode.HALF_EVEN);
        moneyHelper.when(MoneyHelper::getMathContext).thenReturn(new MathContext(19, RoundingMode.HALF_EVEN));
        ThreadLocalContextUtil.setBusinessDates(new HashMap<>(Map.of(BusinessDateType.BUSINESS_DATE, DATE)));

        Office office = mock(Office.class);
        when(office.getId()).thenReturn(OFFICE_ID);
        Client client = client(CLIENT_ID);
        when(client.getOffice()).thenReturn(office);
        ClientRepositoryWrapper clientRepository = mock(ClientRepositoryWrapper.class);
        when(clientRepository.getActiveClientInUserScope(CLIENT_ID)).thenReturn(client);

        ClientCharge charge = mock(ClientCharge.class);
        when(charge.getClient()).thenReturn(client);
        when(charge.getOfficeId()).thenReturn(OFFICE_ID);
        when(charge.getCurrency()).thenReturn(new MonetaryCurrency("USD", 2, null));
        ClientChargeRepositoryWrapper clientChargeRepository = mock(ClientChargeRepositoryWrapper.class);
        when(clientChargeRepository.findOneForUpdate(CHARGE_ID)).thenReturn(charge);
        ClientChargeDefinitionResolver resolver = mock(ClientChargeDefinitionResolver.class);
        when(resolver.applyCurrency(charge))
                .thenReturn(new ClientChargeDefinitionData(3L, true, false, 1, 1, new BigDecimal("20"), "USD", null));

        command = mock(JsonCommand.class);
        when(command.longValueOfParameterNamed(ClientApiConstants.savingsAccountIdParamName)).thenReturn(SAVINGS_ID);
        when(command.extractLocale()).thenReturn(Locale.US);
        when(command.dateFormat()).thenReturn("yyyy-MM-dd");
        when(command.localDateValueOfParameterNamed(ClientApiConstants.transactionDateParamName)).thenReturn(DATE);
        when(command.bigDecimalValueOfParameterNamed(ClientApiConstants.amountParamName)).thenReturn(new BigDecimal("20"));

        PlatformSecurityContext context = mock(PlatformSecurityContext.class);
        when(context.authenticatedUser()).thenReturn(mock(AppUser.class));
        assembler = mock(SavingsAccountAssembler.class);
        savingsDomain = mock(SavingsAccountDomainService.class);
        savings = mock(SavingsAccount.class);
        MonetaryCurrency savingsCurrency = mock(MonetaryCurrency.class);
        when(savingsCurrency.getCode()).thenReturn("USD");
        when(savings.getCurrency()).thenReturn(savingsCurrency);
        when(savings.depositAccountType()).thenReturn(DepositAccountType.SAVINGS_DEPOSIT);
        when(savings.officeId()).thenReturn(OFFICE_ID);
        when(assembler.assembleFromInUserScope(SAVINGS_ID, false)).thenReturn(savings);
        SavingsAccountTransaction withdrawal = mock(SavingsAccountTransaction.class);
        when(withdrawal.getId()).thenReturn(12L);
        when(savingsDomain.handleWithdrawal(eq(savings), any(), eq(DATE), any(), isNull(), any(), eq(false))).thenReturn(withdrawal);
        ClientChargeSavingsFundingServiceImpl fundingService = new ClientChargeSavingsFundingServiceImpl(context, assembler, savingsDomain,
                mock(SavingsAccountTransactionRepository.class), mock(SavingsAccountWritePlatformService.class));

        clientTransactionRepository = mock(ClientTransactionRepository.class);
        doAnswer(invocation -> {
            ClientTransaction transaction = invocation.getArgument(0);
            ReflectionTestUtils.setField(transaction, "id", 5L);
            return transaction;
        }).when(clientTransactionRepository).saveAndFlush(any(ClientTransaction.class));
        underTest = spy(new ClientChargeWritePlatformServiceImpl(mock(ClientChargeReadService.class), resolver, clientRepository,
                mock(ClientChargeDataValidator.class), mock(ConfigurationDomainService.class), mock(HolidayRepositoryWrapper.class),
                mock(WorkingDaysRepositoryWrapper.class), clientChargeRepository, clientTransactionRepository,
                mock(PaymentDetailWritePlatformService.class), mock(ClientJournalEntryWriteService.class),
                mock(ApplicationCurrencyRepositoryWrapper.class), fundingService));
        // Date and amount rules are covered elsewhere; this test is about the funding account.
        doNothing().when(underTest).validatePaymentTransaction(any(), any(), any(), any(), any());
    }

    @AfterEach
    void tearDown() {
        moneyHelper.close();
        ThreadLocalContextUtil.reset();
    }

    @Test
    void rejectsSavingsAccountOfAnotherClient() {
        Client otherClient = client(OTHER_CLIENT_ID);
        when(savings.getClient()).thenReturn(otherClient);

        GeneralPlatformDomainRuleException error = assertThrows(GeneralPlatformDomainRuleException.class,
                () -> underTest.payCharge(CLIENT_ID, CHARGE_ID, command));

        assertEquals("error.msg.client.charge.savings.account.client.mismatch", error.getGlobalisationMessageCode());
        verify(savingsDomain, never()).handleWithdrawal(any(), any(), any(), any(), any(), any(), anyBoolean());
        verify(clientTransactionRepository, never()).saveAndFlush(any());
    }

    @Test
    void rejectsGroupSavingsAccountWithoutClient() {
        when(savings.getClient()).thenReturn(null);
        when(savings.group()).thenReturn(mock(Group.class));

        GeneralPlatformDomainRuleException error = assertThrows(GeneralPlatformDomainRuleException.class,
                () -> underTest.payCharge(CLIENT_ID, CHARGE_ID, command));

        assertEquals("error.msg.client.charge.savings.account.client.mismatch", error.getGlobalisationMessageCode());
        verify(savingsDomain, never()).handleWithdrawal(any(), any(), any(), any(), any(), any(), anyBoolean());
        verify(clientTransactionRepository, never()).saveAndFlush(any());
    }

    @Test
    void withdrawsFromChargedClientsOwnSavingsAccount() {
        Client owner = client(CLIENT_ID);
        when(savings.getClient()).thenReturn(owner);

        underTest.payCharge(CLIENT_ID, CHARGE_ID, command);

        verify(savingsDomain).handleWithdrawal(eq(savings), any(), eq(DATE),
                Mockito.argThat(amount -> amount.compareTo(new BigDecimal("20")) == 0), isNull(), any(), eq(false));
        verify(clientTransactionRepository).saveAndFlush(
                Mockito.<ClientTransaction>argThat(transaction -> Long.valueOf(12L).equals(transaction.getFundingSavingsTransactionId())));
    }

    private static Client client(Long id) {
        Client client = mock(Client.class);
        when(client.getId()).thenReturn(id);
        return client;
    }
}
