package org.rlplayer.android;

import android.util.Log;

import com.hierynomus.msdtyp.AccessMask;
import com.hierynomus.mserref.NtStatus;
import com.hierynomus.msfscc.FileAttributes;
import com.hierynomus.msfscc.fileinformation.FileAllInformation;
import com.hierynomus.msfscc.fileinformation.FileIdBothDirectoryInformation;
import com.hierynomus.mssmb2.SMB2CreateDisposition;
import com.hierynomus.mssmb2.SMB2CreateOptions;
import com.hierynomus.mssmb2.SMB2Dialect;
import com.hierynomus.mssmb2.SMB2ShareAccess;
import com.hierynomus.mssmb2.SMBApiException;
import com.hierynomus.security.bc.BCSecurityProvider;
import com.hierynomus.smbj.SMBClient;
import com.hierynomus.smbj.SmbConfig;
import com.hierynomus.smbj.auth.AuthenticationContext;
import com.hierynomus.smbj.auth.NtlmAuthenticator;
import com.hierynomus.smbj.connection.Connection;
import com.hierynomus.smbj.session.Session;
import com.hierynomus.smbj.share.DiskShare;
import com.hierynomus.smbj.share.File;
import com.hierynomus.smbj.share.Share;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

final class SmbMusicTransport implements NetworkMusicTransport {
    private final SMBClient client;
    private final DiskShare share;
    private final String shareName;
    private final List<String> root;

    SmbMusicTransport(NetworkMusicSource.Connection source) throws IOException {
        URI endpoint = source.endpoint();
        List<String> segments = new ArrayList<>();
        for (String segment : endpoint.getPath().split("/")) {
            if (!segment.isEmpty()) segments.add(segment);
        }
        if (segments.isEmpty()) throw new TransportFailure(UiStrings.t("SMB 地址必须包含共享名称"));
        shareName = segments.get(0);
        root = new ArrayList<>(segments.subList(1, segments.size()));
        SMBClient opened = null;
        String stage = "init";
        try {
            SmbConfig config = SmbConfig.builder()
                    .withDialects(SMB2Dialect.SMB_3_1_1, SMB2Dialect.SMB_3_0_2, SMB2Dialect.SMB_3_0,
                            SMB2Dialect.SMB_2_1, SMB2Dialect.SMB_2_0_2)
                    .withSecurityProvider(new BCSecurityProvider())
                    .withAuthenticators(new NtlmAuthenticator.Factory())
                    .withSigningEnabled(true)
                    .withDfsEnabled(false)
                    .withTimeout(10, TimeUnit.SECONDS)
                    .withSoTimeout(15, TimeUnit.SECONDS)
                    .build();
            opened = new SMBClient(config);
            stage = "connect";
            Connection connection = opened.connect(endpoint.getHost(), endpoint.getPort() < 0 ? 445 : endpoint.getPort());
            stage = "authenticate";
            Session session = connection.authenticate(authentication(source));
            stage = "share";
            Share disk = session.connectShare(shareName);
            if (!(disk instanceof DiskShare)) throw new IOException();
            share = (DiskShare) disk;
            client = opened;
            Log.i("RLPlayerSMB", "connected · " + connection.getNegotiatedProtocol().getDialect());
        } catch (IOException | RuntimeException | LinkageError error) {
            if (opened != null) opened.close();
            throw failure(stage, error);
        }
    }

    private static AuthenticationContext authentication(NetworkMusicSource.Connection source) {
        String user = source.user(), domain = source.domain();
        if (user.isEmpty() || user.equalsIgnoreCase("guest") && source.password().isEmpty()) return AuthenticationContext.guest();
        int separated = user.indexOf('\\');
        if (separated > 0) {
            if (domain.isEmpty()) domain = user.substring(0, separated);
            user = user.substring(separated + 1);
        }
        return new AuthenticationContext(user, source.password().toCharArray(), domain);
    }

    @Override public List<Entry> list(List<String> path) throws IOException {
        try {
            List<Entry> result = new ArrayList<>();
            for (FileIdBothDirectoryInformation file : share.list(path(path))) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
                if (!NetworkMusicSource.validName(file.getFileName())) continue;
                boolean directory = (file.getFileAttributes() & FileAttributes.FILE_ATTRIBUTE_DIRECTORY.getValue()) != 0;
                result.add(new Entry(file.getFileName(), directory, directory ? 0 : file.getEndOfFile(),
                        file.getLastWriteTime().toEpochMillis()));
            }
            return result;
        } catch (IOException | RuntimeException | LinkageError error) {
            throw failure("list", error);
        }
    }

    @Override public Entry stat(List<String> path) throws IOException {
        try {
            FileAllInformation file = share.getFileInformation(path(path));
            boolean directory = file.getStandardInformation().isDirectory();
            String name = path.isEmpty() ? (root.isEmpty() ? shareName : root.get(root.size() - 1)) : path.get(path.size() - 1);
            return new Entry(name, directory, directory ? 0 : file.getStandardInformation().getEndOfFile(),
                    file.getBasicInformation().getLastWriteTime().toEpochMillis());
        } catch (IOException | RuntimeException | LinkageError error) {
            throw failure("stat", error);
        }
    }

    @Override public Reader open(List<String> path) throws IOException {
        File file = null;
        try {
            file = share.openFile(path(path), EnumSet.of(AccessMask.FILE_READ_DATA, AccessMask.FILE_READ_ATTRIBUTES),
                    null, SMB2ShareAccess.ALL, SMB2CreateDisposition.FILE_OPEN,
                    EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE));
            return new SmbReader(file, file.getFileInformation().getStandardInformation().getEndOfFile());
        } catch (IOException | RuntimeException | LinkageError error) {
            if (file != null) file.closeSilently();
            throw failure("open", error);
        }
    }

    @Override public void close() throws IOException {
        try {
            client.close();
        } catch (RuntimeException | LinkageError error) {
            throw failure("disconnect", error);
        }
    }

    private String path(List<String> parts) throws IOException {
        for (String part : parts) {
            if (!NetworkMusicSource.validName(part)) throw new java.io.FileNotFoundException();
        }
        List<String> all = new ArrayList<>(root.size() + parts.size());
        all.addAll(root);
        all.addAll(parts);
        return String.join("\\", all);
    }

    private static IOException failure(String stage, Throwable error) {
        if (error instanceof InterruptedIOException && !(error instanceof java.net.SocketTimeoutException)) {
            return new InterruptedIOException(UiStrings.t("SMB 请求已取消"));
        }
        StringBuilder diagnostic = new StringBuilder(stage);
        NtStatus status = null;
        Throwable cause = error;
        for (int depth = 0; cause != null && depth < 8; depth++, cause = cause.getCause()) {
            diagnostic.append(depth == 0 ? " · " : " → ").append(cause.getClass().getSimpleName());
            if (cause instanceof SMBApiException smb) {
                if (status == null) status = smb.getStatus();
                diagnostic.append(String.format(Locale.ROOT, "(0x%08X)", smb.getStatusCode()));
            }
        }
        Log.w("RLPlayerSMB", diagnostic.toString());
        boolean denied = status == NtStatus.STATUS_ACCESS_DENIED || status == NtStatus.STATUS_LOGON_FAILURE;
        boolean missing = error instanceof java.io.FileNotFoundException || status == NtStatus.STATUS_OBJECT_NAME_NOT_FOUND
                || status == NtStatus.STATUS_OBJECT_PATH_NOT_FOUND || status == NtStatus.STATUS_BAD_NETWORK_NAME;
        String message = denied ? UiStrings.t("SMB 访问被拒绝，请检查账户和共享权限")
                : missing ? UiStrings.t("SMB 文件或目录不存在")
                : UiStrings.t("无法读取 SMB 共享，请检查服务器和网络");
        return new TransportFailure(message + "\n" + diagnostic);
    }

    private static final class SmbReader implements Reader {
        private final File file;
        private final long bytes;

        SmbReader(File file, long bytes) { this.file = file; this.bytes = bytes; }

        @Override public long size() { return bytes; }

        @Override public synchronized int read(long position, byte[] data, int size) throws IOException {
            if (position < 0 || size < 0 || size > data.length) throw new IndexOutOfBoundsException();
            if (size == 0) return 0;
            if (position >= bytes) return -1;
            try {
                int expected = (int) Math.min(size, bytes - position);
                int filled = 0;
                while (filled < expected) {
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
                    int count = file.read(data, position + filled, filled, expected - filled);
                    if (count <= 0) break;
                    filled += count;
                }
                return filled == 0 ? -1 : filled;
            } catch (IOException | RuntimeException | LinkageError error) {
                throw failure("read", error);
            }
        }

        @Override public synchronized void close() throws IOException {
            try {
                file.close();
            } catch (RuntimeException | LinkageError error) {
                throw failure("close", error);
            }
        }
    }
}
