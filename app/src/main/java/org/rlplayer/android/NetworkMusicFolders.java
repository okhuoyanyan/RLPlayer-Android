package org.rlplayer.android;

import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.method.PasswordTransformationMethod;
import android.view.View;
import android.widget.EditText;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Consumer;

final class NetworkMusicFolders implements AutoCloseable {
    private static final int PAGE_SIZE = 80;
    private final MainActivity host;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private PlayerSheet visible;
    private Future<?> work;
    private long generation;

    NetworkMusicFolders(MainActivity host) { this.host = host; }

    void choose() {
        PlayerSheet sheet = new PlayerSheet(host, UiStrings.t("添加网络目录"));
        sheet.option(NetworkMusicSource.SMB, UiStrings.t("连接 Windows 或 NAS 的共享文件夹"), false, () -> form(NetworkMusicSource.SMB));
        sheet.option(NetworkMusicSource.WEBDAV, UiStrings.t("使用 HTTP 或 HTTPS 连接文件服务器"), false, () -> form(NetworkMusicSource.WEBDAV));
        present(sheet);
    }

    private void form(String protocol) {
        boolean smb = NetworkMusicSource.SMB.equals(protocol);
        PlayerSheet sheet = new PlayerSheet(host, protocol);
        PlayerUi ui = host.ui();
        EditText address = input(sheet, UiStrings.t("服务器地址"), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        address.setTag("network-address");
        address.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        EditText domain = smb ? input(sheet, UiStrings.t("域（可选）"), InputType.TYPE_CLASS_TEXT) : null;
        if (domain != null) domain.setTag("network-domain");
        EditText user = input(sheet, UiStrings.t("用户名（可留空）"), InputType.TYPE_CLASS_TEXT);
        user.setTag("network-user");
        EditText password = input(sheet, UiStrings.t("密码"), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        password.setTransformationMethod(PasswordTransformationMethod.getInstance());
        password.setTag("network-password");
        host.hint(sheet.body, smb ? UiStrings.t("例如 smb://192.168.1.8/音乐，默认端口 445")
                : UiStrings.t("例如 https://nas.example.com/dav/音乐"));
        TextView status = ui.label("", 13, ui.muted, false);
        sheet.body.addView(status);
        sheet.keepOpenOption(UiStrings.t("连接"), "", false, () -> {
            NetworkMusicSource.Connection connection;
            try {
                connection = NetworkMusicSource.connection(protocol, value(address), domain == null ? "" : value(domain),
                        value(user), value(password));
            } catch (java.io.IOException invalid) {
                status.setText(invalid.getMessage());
                return;
            }
            status.setText(UiStrings.t("正在读取网络目录…"));
            submit(sheet, () -> children(connection, Collections.emptyList()),
                    folders -> browse(connection, folders), failure -> status.setText(connectionError(failure)));
        });
        present(sheet);
    }

    private EditText input(PlayerSheet sheet, String label, int type) {
        PlayerUi ui = host.ui();
        EditText field = ui.input(label);
        field.setContentDescription(label);
        field.setInputType(type);
        field.setSingleLine(true);
        field.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        sheet.body.addView(field, ui.size(-1, -2));
        ui.gap(sheet.body, 8);
        return field;
    }

    private static String value(EditText input) { return input.getText().toString(); }

    private void browse(NetworkMusicSource.Connection connection, List<NetworkMusicTransport.Entry> folders) {
        PlayerSheet sheet = new PlayerSheet(host, UiStrings.t("选择网络文件夹"));
        Browser browser = new Browser(sheet, connection);
        browser.render(Collections.emptyList(), folders, PAGE_SIZE);
        present(sheet);
    }

    private final class Browser {
        private final PlayerSheet sheet;
        private final NetworkMusicSource.Connection connection;
        private final TextView status;
        private List<String> currentPath;
        private List<NetworkMusicTransport.Entry> currentFolders;
        private int currentLimit;

        Browser(PlayerSheet sheet, NetworkMusicSource.Connection connection) {
            this.sheet = sheet;
            this.connection = connection;
            PlayerUi ui = host.ui();
            status = ui.label("", 13, ui.muted, false);
            status.setPadding(0, ui.dp(5), 0, ui.dp(5));
        }

        void render(List<String> path, List<NetworkMusicTransport.Entry> folders, int limit) {
            currentPath = path;
            currentFolders = folders;
            currentLimit = limit;
            sheet.body.removeAllViews();
            status.setText("");
            location(path);
            if (!path.isEmpty())
                sheet.keepOpenOption(UiStrings.t("上一级"), "", false, () -> open(path.subList(0, path.size() - 1)));
            boolean serverRoot = NetworkMusicSource.SMB.equals(connection.protocol()) && path.isEmpty()
                    && "/".equals(connection.endpoint().getPath());
            if (!serverRoot) {
                sheet.keepOpenOption(UiStrings.t("选择此文件夹"), "", false, () -> {
                    pending(path, UiStrings.t("正在保存网络目录…"));
                    submit(sheet, () -> NetworkMusicSource.remember(host, connection, path), saved -> {
                        sheet.dismiss();
                        host.library().scanNetworkDirectory(saved.id());
                        host.navigate(MainActivity.LIBRARY);
                    }, failure -> restore(UiStrings.t("无法保存网络目录")));
                });
            }
            for (int index = 0; index < Math.min(limit, folders.size()); index++) {
                NetworkMusicTransport.Entry entry = folders.get(index);
                sheet.keepOpenOption(entry.name(), "", false, () -> {
                    List<String> next = new ArrayList<>(path);
                    next.add(entry.name());
                    open(next);
                });
            }
            if (folders.isEmpty()) host.hint(sheet.body, UiStrings.t("没有子文件夹"));
            if (folders.size() > limit)
                sheet.keepOpenOption(UiStrings.t("显示更多文件夹"), "", false, () -> render(path, folders, limit + PAGE_SIZE));
        }

        private void open(List<String> path) {
            pending(path, UiStrings.t("正在读取网络目录…"));
            submit(sheet, () -> children(connection, path),
                    folders -> render(path, folders, PAGE_SIZE), failure -> restore(connectionError(failure)));
        }

        private void pending(List<String> path, String message) {
            sheet.body.removeAllViews();
            location(path);
            status.setText(message);
        }

        private void location(List<String> path) {
            host.hint(sheet.body, connection.endpoint().getHost() + connection.endpoint().getPath() + String.join("/", path));
            sheet.body.addView(status);
        }

        private void restore(String message) {
            render(currentPath, currentFolders, currentLimit);
            status.setText(message);
        }
    }

    private static List<NetworkMusicTransport.Entry> children(NetworkMusicSource.Connection connection, List<String> path)
            throws java.io.IOException {
        try (NetworkMusicTransport transport = connection.connect()) {
            List<NetworkMusicTransport.Entry> folders = new ArrayList<>();
            for (NetworkMusicTransport.Entry entry : transport.list(path)) {
                if (entry.directory() && NetworkMusicSource.validName(entry.name())) folders.add(entry);
            }
            folders.sort(Comparator.comparing(NetworkMusicTransport.Entry::name, String.CASE_INSENSITIVE_ORDER)
                    .thenComparing(NetworkMusicTransport.Entry::name));
            return folders;
        }
    }

    void saved() {
        PlayerSheet sheet = new PlayerSheet(host, UiStrings.t("已添加的网络目录"));
        host.hint(sheet.body, UiStrings.t("正在读取网络目录…"));
        present(sheet);
        submit(sheet, () -> NetworkMusicSource.list(host), sources -> {
            sheet.body.removeAllViews();
            if (sources.isEmpty()) host.hint(sheet.body, UiStrings.t("尚未添加网络目录"));
            for (NetworkMusicSource.Saved source : sources) {
                sheet.option(source.label(), source.server(), false, () -> actions(source));
            }
        }, failure -> {
            sheet.body.removeAllViews();
            host.hint(sheet.body, UiStrings.t("无法读取已保存的网络目录"));
        });
    }

    private void actions(NetworkMusicSource.Saved source) {
        PlayerSheet sheet = new PlayerSheet(host, source.label());
        sheet.option(UiStrings.t("重新扫描此网络目录"), source.server(), false, () -> {
            host.library().scanNetworkDirectory(source.id());
            host.navigate(MainActivity.LIBRARY);
        });
        sheet.option(UiStrings.t("移除此网络目录"), "", false, () -> host.confirm(
                UiStrings.t("移除此网络目录"), UiStrings.t("这只会移除曲库中的记录，不影响服务器文件。"), () ->
                        host.library().removeNetworkDirectory(source.id(), removed -> {
                            if (host.closed()) return;
                            if (removed) saved();
                            else host.toast(UiStrings.t("无法移除网络目录"));
                        })));
        present(sheet);
    }

    private static String connectionError(Exception failure) {
        return failure instanceof NetworkMusicTransport.TransportFailure ? failure.getMessage()
                : UiStrings.t("无法读取网络目录，请检查连接");
    }

    private void present(PlayerSheet sheet) {
        if (visible != null) visible.dismiss();
        visible = sheet;
        sheet.onDismiss(() -> {
            if (visible != sheet) return;
            visible = null;
            cancel();
        });
        sheet.present();
    }

    private <T> void submit(PlayerSheet sheet, Callable<T> task, Consumer<T> success, Consumer<Exception> failure) {
        cancel();
        long ticket = generation;
        work = worker.submit(() -> {
            T result;
            try { result = task.call(); }
            catch (Exception unavailable) {
                main.post(() -> { if (visible == sheet && generation == ticket) failure.accept(unavailable); });
                return;
            }
            main.post(() -> { if (visible == sheet && generation == ticket) success.accept(result); });
        });
    }

    private void cancel() {
        generation++;
        if (work != null) work.cancel(true);
        work = null;
    }

    @Override public void close() {
        if (visible != null) visible.dismiss();
        cancel();
        worker.shutdownNow();
    }
}
