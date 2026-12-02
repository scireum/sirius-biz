/*
 * Made with all the love in the world
 * by scireum in Stuttgart, Germany
 *
 * Copyright by scireum GmbH
 * https://www.scireum.de - info@scireum.de
 */

package sirius.biz.tenants.mongo

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import sirius.biz.importer.Importer
import sirius.biz.tenants.UserAccountTenantExportExtender
import sirius.biz.tenants.jdbc.SQLTenant
import sirius.biz.tenants.jdbc.SQLUserAccount
import sirius.biz.tenants.jdbc.SQLUserAccountImportHandler
import sirius.db.jdbc.OMA
import sirius.db.jdbc.SQLEntity
import sirius.kernel.SiriusExtension
import sirius.kernel.commons.Strings
import sirius.kernel.commons.Values
import sirius.kernel.di.std.Part
import java.time.Duration
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Tests the [SQLUserAccountImportHandler] and the [UserAccountTenantExportExtender].
 */
@ExtendWith(SiriusExtension::class)
class SqlUserAccountImportHandlerTest {

    companion object {
        @Part
        private lateinit var oma: OMA

        @BeforeAll
        @JvmStatic
        fun setup() {
            oma.readyFuture.await(Duration.ofSeconds(60))
        }
    }

    private lateinit var importer: Importer

    private val createdEntities = mutableListOf<SQLEntity>()

    @BeforeEach
    fun initImporter() {
        importer = Importer("testImporter")
    }

    @AfterEach
    fun closeImporter() {
        importer.close()
        createdEntities.reversed().forEach { oma.forceDelete(it) }
        createdEntities.clear()
    }

    @ParameterizedTest()
    @CsvSource(
        "trace_createdAt",
        "userAccountData_login_username",
        "userAccountData_email",
        "userAccountData_person_salutation",
        "userAccountData_person_title",
        "userAccountData_person_firstname",
        "userAccountData_person_lastname",
        "tenant-account-number",
        "tenant-name",
        "userAccountData_permissions_permissions",
        "userAccountData_login_accountLocked",
        "performance-flags",
        "userAccountData_login_lastSeen",
        "userAccountData_login_lastLogin",
        "userAccountData_login_numberOfLogins",
        "userAccountData_login_lastExternalLogin",
        "userAccountData_login_lastPasswordChange"
    )
    fun `default export mappings contain the expected columns`(expectedColumnName: String) {
        val result = createHandler().getDefaultExportMapping()

        assertContains(
            result,
            expectedColumnName,
            "getDefaultExportMapping() does not contain column $expectedColumnName"
        )
    }

    @Test
    fun `export dictionary resolves the tenant columns of a template by their aliases`() {
        val dictionary = createHandler().getExportDictionary()

        assertNotNull(dictionary.findField(UserAccountTenantExportExtender.TENANT_ACCOUNT_NUMBER.name).orElse(null))
        assertNotNull(dictionary.findField(UserAccountTenantExportExtender.TENANT_NAME.name).orElse(null))

        dictionary.determineMappingFromHeadings(Values.of(listOf("tenantName", "tenantAccountNumber")), false)

        assertEquals(
            listOf(
                UserAccountTenantExportExtender.TENANT_NAME.name,
                UserAccountTenantExportExtender.TENANT_ACCOUNT_NUMBER.name
            ),
            dictionary.mappings
        )
    }

    @Test
    fun `tenant columns are extracted from the tenant of the user`() {
        val tenant = SQLTenant()
        tenant.tenantData.name = "UserAccountTenantExport-" + Strings.generateCode(8)
        tenant.tenantData.accountNumber = Strings.generateCode(8)
        oma.update(tenant)
        createdEntities.add(tenant)

        val user = SQLUserAccount()
        user.tenant.setValue(tenant)
        user.userAccountData.login.username = "tenant-export-" + Strings.generateCode(8).lowercase()
        user.userAccountData.email = user.userAccountData.login.username + "@test.test"
        oma.update(user)
        createdEntities.add(user)

        val handler = createHandler()

        assertEquals(
            tenant.tenantData.accountNumber,
            handler.createExtractor(UserAccountTenantExportExtender.TENANT_ACCOUNT_NUMBER.name).apply(user)
        )
        assertEquals(
            tenant.tenantData.name,
            handler.createExtractor(UserAccountTenantExportExtender.TENANT_NAME.name).apply(user)
        )
    }

    @Test
    fun `tenant columns are empty if the user has no tenant`() {
        val handler = createHandler()

        assertNull(handler.createExtractor(UserAccountTenantExportExtender.TENANT_ACCOUNT_NUMBER.name)
                       .apply(SQLUserAccount()))
        assertNull(handler.createExtractor(UserAccountTenantExportExtender.TENANT_NAME.name).apply(SQLUserAccount()))
    }

    private fun createHandler() =
        SQLUserAccountImportHandler.SQLUserAccountImportHandlerFactory()
            .create(SQLUserAccount::class.java, importer.context) as SQLUserAccountImportHandler
}
