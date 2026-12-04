/*
 * Made with all the love in the world
 * by scireum in Stuttgart, Germany
 *
 * Copyright by scireum GmbH
 * https://www.scireum.de - info@scireum.de
 */

package sirius.biz.tenants;

import sirius.biz.importer.BaseImportHandler;
import sirius.biz.importer.EntityImportHandlerExtender;
import sirius.biz.importer.ImporterContext;
import sirius.biz.importer.format.FieldDefinition;
import sirius.db.mixing.BaseEntity;
import sirius.db.mixing.EntityDescriptor;
import sirius.db.mixing.Mapping;
import sirius.kernel.di.std.Part;
import sirius.kernel.di.std.Register;

import javax.annotation.Nullable;
import java.util.Optional;
import java.util.function.BiConsumer;
import java.util.function.Function;

/**
 * Adds the computed fields <tt>tenant-account-number</tt> and <tt>tenant-name</tt> to the export of
 * {@link UserAccount user accounts}.
 * <p>
 * These fields contain the account number and the name of the tenant the exported user belongs to. As these values
 * are not stored in the user account itself, they are resolved via the tenant cache.
 */
@Register(framework = Tenants.FRAMEWORK_TENANTS)
public class UserAccountTenantExportExtender implements EntityImportHandlerExtender {

    /**
     * Contains the mapping to use when exporting the account number of the tenant a user belongs to.
     */
    public static final Mapping TENANT_ACCOUNT_NUMBER = Mapping.named("tenant-account-number");

    /**
     * Contains the mapping to use when exporting the name of the tenant a user belongs to.
     */
    public static final Mapping TENANT_NAME = Mapping.named("tenant-name");

    @Part
    private Tenants<?, ?, ?> tenants;

    @Override
    public FieldDefinition resolveCustomField(BaseImportHandler<? extends BaseEntity<?>> handler,
                                              EntityDescriptor descriptor,
                                              String field) {
        if (!isUserAccount(descriptor)) {
            return null;
        }
        if (TENANT_ACCOUNT_NUMBER.getName().equals(field)) {
            return FieldDefinition.stringField(field)
                                  .withLabel("$UserAccount.tenantAccountNumber")
                                  .addAlias("tenantAccountNumber");
        }
        if (TENANT_NAME.getName().equals(field)) {
            return FieldDefinition.stringField(field).withLabel("$UserAccount.tenantName").addAlias("tenantName");
        }

        return null;
    }

    @Nullable
    @Override
    public <E extends BaseEntity<?>> Function<? super E, ?> createExtractor(BaseImportHandler<E> handler,
                                                                            EntityDescriptor descriptor,
                                                                            ImporterContext context,
                                                                            String fieldToExport) {
        if (!isUserAccount(descriptor)) {
            return null;
        }
        if (TENANT_ACCOUNT_NUMBER.getName().equals(fieldToExport)) {
            return userAccount -> fetchTenantData(userAccount).map(TenantData::getAccountNumber).orElse(null);
        }
        if (TENANT_NAME.getName().equals(fieldToExport)) {
            return userAccount -> fetchTenantData(userAccount).map(TenantData::getName).orElse(null);
        }

        return null;
    }

    @Override
    public void collectDefaultExportableMappings(BaseImportHandler<? extends BaseEntity<?>> handler,
                                                 EntityDescriptor descriptor,
                                                 BiConsumer<Integer, Mapping> collector) {
        if (isUserAccount(descriptor)) {
            collector.accept(160, TENANT_ACCOUNT_NUMBER);
            collector.accept(170, TENANT_NAME);
        }
    }

    private boolean isUserAccount(EntityDescriptor descriptor) {
        return UserAccount.class.isAssignableFrom(descriptor.getType());
    }

    private Optional<TenantData> fetchTenantData(BaseEntity<?> userAccount) {
        return tenants.fetchCachedTenant(userAccount.as(UserAccount.class).getTenantAsString())
                      .map(Tenant::getTenantData);
    }
}
