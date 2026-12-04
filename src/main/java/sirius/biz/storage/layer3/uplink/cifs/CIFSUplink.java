/*
 * Made with all the love in the world
 * by scireum in Stuttgart, Germany
 *
 * Copyright by scireum GmbH
 * https://www.scireum.de - info@scireum.de
 */

package sirius.biz.storage.layer3.uplink.cifs;

import org.codelibs.jcifs.smb.CIFSContext;
import org.codelibs.jcifs.smb.CIFSException;
import org.codelibs.jcifs.smb.config.BaseConfiguration;
import org.codelibs.jcifs.smb.context.BaseContext;
import org.codelibs.jcifs.smb.impl.NtlmPasswordAuthenticator;
import org.codelibs.jcifs.smb.impl.SmbException;
import org.codelibs.jcifs.smb.impl.SmbFile;
import sirius.biz.storage.layer3.FileSearch;
import sirius.biz.storage.layer3.MutableVirtualFile;
import sirius.biz.storage.layer3.VirtualFile;
import sirius.biz.storage.layer3.uplink.ConfigBasedUplink;
import sirius.biz.storage.layer3.uplink.UplinkFactory;
import sirius.biz.storage.util.StorageUtils;
import sirius.kernel.commons.Strings;
import sirius.kernel.commons.Value;
import sirius.kernel.di.std.Register;
import sirius.kernel.health.Exceptions;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.MalformedURLException;
import java.util.Arrays;
import java.util.Comparator;
import java.util.function.Function;

/**
 * Provides an uplink which maps into a given CIFS mount point.
 */
public class CIFSUplink extends ConfigBasedUplink {

    /**
     * Creates a new uplink for config sections which use "cifs" as type.
     */
    @Register
    public static class Factory implements UplinkFactory {

        @Override
        public ConfigBasedUplink make(String id, Function<String, Value> config) {
            String url = config.apply("url").asString();
            String domain = config.apply("domain").asString();
            String user = config.apply("user").asString();
            String password = config.apply("password").asString();

            try {
                if (Strings.isFilled(user)) {
                    if (Strings.isEmpty(domain)) {
                        throw new IllegalArgumentException("A user has been specified but no domain was given!");
                    }
                    CIFSContext context =
                            new BaseContext(new BaseConfiguration(true)).withCredentials(new NtlmPasswordAuthenticator(
                                    domain,
                                    user,
                                    password));
                    return new CIFSUplink(id, config, context, new SmbFile(url, context));
                } else {
                    CIFSContext context = new BaseContext(new BaseConfiguration(true));
                    return new CIFSUplink(id, config, context, new SmbFile(url, context));
                }
            } catch (CIFSException exception) {
                throw new IllegalArgumentException(Strings.apply(
                        "An error occurred when talking to the CIFS file system: %s - %s",
                        url,
                        exception.getMessage()));
            } catch (MalformedURLException exception) {
                throw new IllegalArgumentException(Strings.apply("An invalid url (%s) was given: %s",
                                                                 url,
                                                                 exception.getMessage()));
            }
        }

        @Nonnull
        @Override
        public String getName() {
            return "cifs";
        }
    }

    private static final Comparator<SmbFile> SORT_BY_DIRECTORY = Comparator.comparing(file -> {
        try {
            return file.isDirectory() ? 0 : 1;
        } catch (SmbException exception) {
            Exceptions.handle()
                      .to(StorageUtils.LOG)
                      .error(exception)
                      .withSystemErrorMessage("Layer 3/CIFS: Cannot determine if the file: %s is a directory: %s (%s)",
                                              file.getName())
                      .handle();
            return 0;
        }
    });
    private static final Comparator<SmbFile> SORT_BY_NAME = Comparator.comparing(file -> file.getName().toLowerCase());

    protected SmbFile smbRoot;
    protected CIFSContext context;

    protected CIFSUplink(String id, Function<String, Value> config, CIFSContext context, SmbFile smbRoot) {
        super(id, config);
        this.context = context;
        this.smbRoot = smbRoot;
    }

    @Override
    @Nullable
    protected VirtualFile findChildInDirectory(VirtualFile parent, String name) {
        try {
            SmbFile parentFile = parent.tryAs(SmbFile.class)
                                       .orElseThrow(() -> new IllegalArgumentException(Strings.apply(
                                               "Invalid parent: %s! Expected a SmbFile!",
                                               parent)));
            SmbFile child = new SmbFile(parentFile, name);
            if (child.isDirectory()) {
                return wrapSmbFile(parent, new SmbFile(parentFile, name + "/"));
            }
            return wrapSmbFile(parent, child);
        } catch (Exception exception) {
            throw Exceptions.handle()
                            .to(StorageUtils.LOG)
                            .error(exception)
                            .withSystemErrorMessage("Layer 3/CIFS: Cannot resolve file: %s in parent: %s - %s (%s)",
                                                    name,
                                                    parent)
                            .handle();
        }
    }

    private MutableVirtualFile wrapSmbFile(VirtualFile parent, SmbFile file) {
        String filename = file.getName();
        if (filename.endsWith("/")) {
            filename = filename.substring(0, filename.length() - 1);
        }

        MutableVirtualFile result = createVirtualFile(parent, filename);

        result.withExistsFlagSupplier(this::existsFlagSupplier)
              .withDirectoryFlagSupplier(this::isDirectoryFlagSupplier)
              .withSizeSupplier(this::sizeSupplier)
              .withLastModifiedSupplier(this::lastModifiedSupplier)
              .withDeleteHandler(this::deleteHandler)
              .withInputStreamSupplier(this::inputStreamSupplier)
              .withOutputStreamSupplier(this::outputStreamSupplier)
              .withRenameHandler(this::renameHandler)
              .withCreateDirectoryHandler(this::createDirectoryHandler)
              .withCanFastMoveHandler(this::canFastMoveHandler)
              .withFastMoveHandler(this::fastMoveHandler)
              .withReadOnlyFlagSupplier(this::isReadOnlySupplier)
              .withReadOnlyHandler(this::readOnlyHandler);

        result.attach(file);
        result.attach(this);
        return result;
    }

    private boolean fastMoveHandler(VirtualFile file, VirtualFile newParent) {
        try {
            file.as(SmbFile.class).renameTo(new SmbFile(newParent.as(SmbFile.class), file.name()));
            return true;
        } catch (Exception exception) {
            throw Exceptions.handle()
                            .to(StorageUtils.LOG)
                            .error(exception)
                            .withSystemErrorMessage("Layer 3/CIFS: Cannot move %s to %s: %s (%s)", file, name)
                            .handle();
        }
    }

    private boolean canFastMoveHandler(VirtualFile file, VirtualFile newParent) {
        return !readonly && this.equals(file.tryAs(CIFSUplink.class).orElse(null)) && this.equals(newParent.tryAs(
                CIFSUplink.class).orElse(null));
    }

    private boolean renameHandler(VirtualFile file, String name) {
        try {
            file.as(SmbFile.class).renameTo(new SmbFile(file.parent().as(SmbFile.class), name));
            return true;
        } catch (Exception exception) {
            throw Exceptions.handle()
                            .to(StorageUtils.LOG)
                            .error(exception)
                            .withSystemErrorMessage("Layer 3/CIFS: Cannot rename %s to %s: %s (%s)", file, name)
                            .handle();
        }
    }

    private boolean createDirectoryHandler(VirtualFile file) {
        try {
            file.as(SmbFile.class).mkdirs();
            return true;
        } catch (Exception exception) {
            throw Exceptions.handle()
                            .to(StorageUtils.LOG)
                            .error(exception)
                            .withSystemErrorMessage("Layer 3/CIFS: Cannot create %s as directory: %s (%s)", file)
                            .handle();
        }
    }

    private boolean existsFlagSupplier(VirtualFile file) {
        try {
            return file.as(SmbFile.class).exists();
        } catch (Exception exception) {
            throw Exceptions.handle()
                            .to(StorageUtils.LOG)
                            .error(exception)
                            .withSystemErrorMessage("Layer 3/CIFS: Cannot determine if %s exists: %s (%s)", file)
                            .handle();
        }
    }

    private InputStream inputStreamSupplier(VirtualFile file) {
        try {
            return file.as(SmbFile.class).getInputStream();
        } catch (Exception exception) {
            throw Exceptions.handle()
                            .to(StorageUtils.LOG)
                            .error(exception)
                            .withSystemErrorMessage("Layer 3/CIFS: Cannot open InputStream for %s: %s (%s)", file)
                            .handle();
        }
    }

    private OutputStream outputStreamSupplier(VirtualFile file) {
        try {
            return file.as(SmbFile.class).getOutputStream();
        } catch (Exception exception) {
            throw Exceptions.handle()
                            .to(StorageUtils.LOG)
                            .error(exception)
                            .withSystemErrorMessage("Layer 3/CIFS: Cannot open OutputStream for %s: %s (%s)", file)
                            .handle();
        }
    }

    private boolean deleteHandler(VirtualFile file) {
        try {
            file.as(SmbFile.class).delete();
            return true;
        } catch (Exception exception) {
            throw Exceptions.handle()
                            .to(StorageUtils.LOG)
                            .error(exception)
                            .withSystemErrorMessage("Layer 3/CIFS: Cannot delete %s: %s (%s)", file)
                            .handle();
        }
    }

    private boolean readOnlyHandler(VirtualFile file, boolean readOnly) {
        try {
            if (readOnly) {
                file.as(SmbFile.class).setReadOnly();
            } else {
                file.as(SmbFile.class).setReadWrite();
            }
            return true;
        } catch (Exception exception) {
            throw Exceptions.handle()
                            .to(StorageUtils.LOG)
                            .error(exception)
                            .withSystemErrorMessage("Layer 3/CIFS: Cannot change read-only state on %s to %s: %s (%s)",
                                                    file,
                                                    readOnly)
                            .handle();
        }
    }

    private boolean isReadOnlySupplier(VirtualFile file) {
        try {
            SmbFile smbFile = file.as(SmbFile.class);
            if (smbFile.exists()) {
                return !smbFile.canWrite();
            }
            try (SmbFile parentFile = new SmbFile(smbFile.getParent(), smbFile.getContext())) {
                return !parentFile.exists() || !parentFile.isDirectory() || !parentFile.canWrite();
            }
        } catch (Exception exception) {
            throw Exceptions.handle()
                            .to(StorageUtils.LOG)
                            .error(exception)
                            .withSystemErrorMessage("Layer 3/CIFS: Cannot determine if %s is read-only: %s (%s)", file)
                            .handle();
        }
    }

    private boolean isDirectoryFlagSupplier(VirtualFile file) {
        try {
            return file.as(SmbFile.class).isDirectory();
        } catch (Exception exception) {
            throw Exceptions.handle()
                            .to(StorageUtils.LOG)
                            .error(exception)
                            .withSystemErrorMessage("Layer 3/CIFS: Cannot determine if %s is a directory: %s (%s)",
                                                    file)
                            .handle();
        }
    }

    private long sizeSupplier(VirtualFile file) {
        try {
            SmbFile smbFile = file.as(SmbFile.class);
            if (smbFile.isDirectory()) {
                return 0;
            }

            return smbFile.length();
        } catch (Exception exception) {
            throw Exceptions.handle()
                            .to(StorageUtils.LOG)
                            .error(exception)
                            .withSystemErrorMessage("Layer 3/CIFS: Cannot determine the size of %s - %s (%s)", file)
                            .handle();
        }
    }

    private long lastModifiedSupplier(VirtualFile file) {
        try {
            return file.as(SmbFile.class).getLastModified();
        } catch (Exception exception) {
            throw Exceptions.handle()
                            .to(StorageUtils.LOG)
                            .error(exception)
                            .withSystemErrorMessage("Layer 3/CIFS: Cannot determine last modified of %s - %s (%s)",
                                                    file)
                            .handle();
        }
    }

    @Override
    protected void enumerateDirectoryChildren(@Nonnull VirtualFile parent, FileSearch search) {
        SmbFile parentFile = parent.tryAs(SmbFile.class)
                                   .orElseThrow(() -> new IllegalArgumentException(Strings.apply(
                                           "Invalid parent: %s! Expected a SmbFile!",
                                           parent)));
        try {
            SmbFile[] children = parentFile.listFiles();
            Arrays.sort(children, SORT_BY_DIRECTORY.thenComparing(SORT_BY_NAME));
            for (SmbFile smbFile : children) {
                if (!search.processResult(wrapSmbFile(parent, smbFile))) {
                    return;
                }
            }
        } catch (SmbException exception) {
            throw Exceptions.handle()
                            .to(StorageUtils.LOG)
                            .error(exception)
                            .withSystemErrorMessage("Layer 3/CIFS: Cannot iterate over children of %s - %s (%s)",
                                                    parent)
                            .handle();
        }
    }

    @Override
    protected MutableVirtualFile createDirectoryFile(@Nonnull VirtualFile parent) {
        MutableVirtualFile mutableVirtualFile = MutableVirtualFile.checkedCreate(parent, getDirectoryName());
        mutableVirtualFile.attach(smbRoot);
        return mutableVirtualFile;
    }
}
