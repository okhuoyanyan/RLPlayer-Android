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

    void chooseStreaming() {
        PlayerSheet sheet = new PlayerSheet(host, UiStrings.t("流媒体服务器设置"));
        for (String protocol : new String[]{NetworkMusicSource.EMBY, NetworkMusicSource.SUBSONIC}) {
            sheet.option(protocol, UiStrings.t("连接音乐服务器，支持高解析无损直连播放"), false, () -> form(protocol));
        }
        sheet.option(UiStrings.t("管理已添加流媒体与网络目录"), "", false, this::saved);
        present(sheet);
    }

    void chooseCloudStorage() {
        PlayerSheet sheet = new PlayerSheet(host, UiStrings.t("网盘与共享挂载设置"));
        sheet.option(NetworkMusicSource.BAIDU, UiStrings.t("通过 OpenList 在本机授权，不需要电脑"), false, this::baidu);
        sheet.option(UiStrings.t("其他网盘 (OpenList)"), UiStrings.t("阿里云盘、夸克、115、123 等网盘官方接口或自建 OpenList"), false,
                () -> new OpenListLogin(host, this).choose());
        sheet.option(NetworkMusicSource.SMB, UiStrings.t("连接 Windows 或 NAS 的共享文件夹"), false, () -> form(NetworkMusicSource.SMB));
        sheet.option(NetworkMusicSource.WEBDAV, UiStrings.t("使用 HTTP 或 HTTPS 连接文件服务器"), false, () -> form(NetworkMusicSource.WEBDAV));
        sheet.option(UiStrings.t("管理已添加网盘与目录"), "", false, this::saved);
        present(sheet);
    }

    void choose() {
        PlayerSheet sheet = new PlayerSheet(host, UiStrings.t("添加网络目录"));
        sheet.option(NetworkMusicSource.BAIDU, UiStrings.t("通过 OpenList 在本机授权，不需要电脑"), false, this::baidu);
        sheet.option(UiStrings.t("其他网盘"),UiStrings.t("网盘官方接口或自建 OpenList"),false,
                ()->new OpenListLogin(host,this).choose());
        for(String protocol:new String[]{NetworkMusicSource.EMBY,NetworkMusicSource.SUBSONIC})
            sheet.option(protocol, UiStrings.t("连接音乐服务器，播放原始文件"), false, () -> form(protocol));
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
                : NetworkMusicSource.WEBDAV.equals(protocol) ? UiStrings.t("例如 https://nas.example.com/dav/音乐")
                : UiStrings.t("填服务器首页地址。账号需要读取原始文件的权限。建议使用 HTTPS，只有可信局域网 IP 可以使用 HTTP。"));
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
            connect(sheet,status,()->connection.musicServer()?ServerMusicTransport.login(connection,MediaHttp.CLIENT):connection);
        });
        present(sheet);
    }

    private record Root(NetworkMusicSource.Connection account,List<NetworkMusicTransport.Entry> items) {}

    void connect(PlayerSheet sheet,TextView status,Callable<NetworkMusicSource.Connection> login){
        submit(sheet,()->{
            var account=login.call();
            var items=children(account,Collections.emptyList());
            if(account.musicServer())NetworkMusicSource.rotate(host,account);
            return new Root(OpenListTransport.latest(account),items);
        },root->browse(root.account(),root.items()),failure->status.setText(connectionError(failure)));
    }

    private void baidu(){
        PlayerSheet sheet=new PlayerSheet(host,NetworkMusicSource.BAIDU);
        host.hint(sheet.body,UiStrings.t("在 OpenList 官网选择百度，勾选使用 OpenList 提供的参数。完成授权后可粘贴整段授权结果、含结果的 OpenList 官方链接，或单独的刷新令牌。"));
        sheet.keepOpenOption(UiStrings.t("打开 OpenList 授权页"),"api.oplist.org",false,()->{
            try{host.startActivity(new android.content.Intent(android.content.Intent.ACTION_VIEW,
                    android.net.Uri.parse(BaiduMusicTransport.AUTHORIZE)));}
            catch(android.content.ActivityNotFoundException unavailable){host.toast(UiStrings.t("请在浏览器打开 api.oplist.org"));}
        });
        EditText token=input(sheet,UiStrings.t("刷新令牌或授权结果"),InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_PASSWORD);
        OpenListLogin.grantInput(token);
        host.hint(sheet.body,UiStrings.t("授权信息用手机密钥加密保存。续期时将刷新令牌发送给 OpenList，浏览和读取文件直接连接百度。移除所有相关目录后不再保存此账号。"));
        TextView status=host.ui().label("",13,host.ui().muted,false);sheet.body.addView(status);
        sheet.keepOpenOption(UiStrings.t("验证授权并选择目录"),"",false,()->{
            String input=value(token);token.setText("");
            status.setText(UiStrings.t("正在验证网盘授权…"));
            connect(sheet,status,()->BaiduMusicTransport.authorize(host,MediaHttp.CLIENT,input));
        });
        present(sheet);
    }

    void offline(MusicLibrary.Track track){
        PlayerSheet sheet=new PlayerSheet(host,UiStrings.t("离线缓存"));
        java.io.File current=OfflineMusic.saved(host,track.uri);
        host.hint(sheet.body,track.title);
        host.hint(sheet.body,UiStrings.t("已缓存的歌曲优先播放本机副本。刷新缓存可取得最新文件。移除网络目录时会一起移除缓存。"));
        if(current!=null)sheet.option(UiStrings.t("移除本机缓存"),size(current.length()),false,
                ()->host.toast(UiStrings.t(OfflineMusic.remove(host,track.uri)?"已移除缓存":"无法移除缓存")));
        sheet.keepOpenOption(UiStrings.t(current==null?"缓存到本机":"刷新缓存"),"",false,()->{
            sheet.body.removeAllViews();host.hint(sheet.body,track.title);
            TextView progress=host.ui().label(UiStrings.t("正在读取…"),14,host.ui().muted,false);
            sheet.body.addView(progress);
            sheet.option(UiStrings.t("取消"),"",false,sheet::dismiss);
            submit(sheet,()->OfflineMusic.fetch(host,track.uri,(n,total)->main.post(()->{
                if(visible==sheet)progress.setText(size(n)+" / "+size(total));
            })),n->{sheet.dismiss();host.toast(UiStrings.t("已缓存到本机"));},failure->{
                progress.setText(connectionError(failure));sheet.option(UiStrings.t("重试"),"",false,()->offline(track));
            });
        });
        present(sheet);
    }
    private String size(long bytes){return android.text.format.Formatter.formatShortFileSize(host,bytes);}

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
            if(path.isEmpty() && NetworkMusicSource.EMBY.equals(connection.protocol())) {
                sheet.keepOpenOption(UiStrings.t("选择 Emby 音乐库"),"",false,()->{
                    pending(path,UiStrings.t("正在读取网络目录…"));
                    submit(sheet,()->new ServerMusicTransport(connection,MediaHttp.CLIENT).libraries(),views->{
                        restore(views.isEmpty()?UiStrings.t("该账号没有独立音乐库，可直接选择专辑"):"");
                        if(views.isEmpty())return;
                        String[] labels=new String[views.size()];
                        for(int i=0;i<labels.length;i++)labels[i]=connection.display(views.get(i).name());
                        host.dialog().setTitle(UiStrings.t("选择 Emby 音乐库")).setItems(labels,(d,i)->{
                            if(visible==sheet)open(Collections.singletonList(views.get(i).name()));
                        }).show();
                    },ex->restore(connectionError(ex)));
                });
            }
            if(connection.cloud())
                host.hint(sheet.body,UiStrings.t("快速入库按目录和文件名添加歌曲，保留旧曲目。完整扫描会读取标签、分轨与封面，并核对已移走的歌曲。"));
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
                sheet.keepOpenOption(connection.display(entry.name()), "", false, () -> {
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
            List<String> names=new ArrayList<>(); for(String name:path)names.add(connection.display(name));
            host.hint(sheet.body, connection.endpoint().getHost() + connection.endpoint().getPath() + String.join("/", names));
            sheet.body.addView(status);
        }

        private void restore(String message) {
            render(currentPath, currentFolders, currentLimit);
            status.setText(message);
        }
    }

    private List<NetworkMusicTransport.Entry> children(NetworkMusicSource.Connection connection, List<String> path)
            throws java.io.IOException {
        try (NetworkMusicTransport transport = connection.connect(host)) {
            List<NetworkMusicTransport.Entry> folders = new ArrayList<>();
            for (NetworkMusicTransport.Entry entry : transport.list(path)) {
                if (entry.directory() && NetworkMusicSource.validName(entry.name())) folders.add(entry);
            }
            folders.sort(Comparator.comparing((NetworkMusicTransport.Entry e)->connection.display(e.name()), String.CASE_INSENSITIVE_ORDER)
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
        sheet.option(UiStrings.t("浏览并添加其他目录"), source.server(), false, () -> {
            PlayerSheet progress = new PlayerSheet(host, source.server());
            TextView status = host.ui().label(UiStrings.t("正在读取网络目录…"),13,host.ui().muted,false);
            progress.body.addView(status);
            present(progress);
            connect(progress,status,()->NetworkMusicSource.read(host,source.id()).connection());
        });
        if(source.connection().cloud()){
            boolean full=NetworkMusicSource.fullScan(host,source.id());
            sheet.option(UiStrings.t(full?"切回快速扫描":"开启完整扫描"),
                    UiStrings.t("完整扫描会为每首歌读取标签和封面，建议在 Wi-Fi 下使用"),false,()->{
                host.getSharedPreferences("cloud-options",0).edit().putBoolean(source.id(),!full).apply();
                host.library().scanNetworkDirectory(source.id());host.navigate(MainActivity.LIBRARY);
            });
            if(NetworkMusicSource.BAIDU.equals(source.connection().protocol()))
                sheet.option(UiStrings.t("重新授权百度网盘"),"",false,this::baidu);
        }
        else if(source.connection().musicServer())
            sheet.option(UiStrings.t("重新登录音乐服务器"),"",false,()->form(source.connection().protocol()));
        sheet.option(UiStrings.t("重新扫描此网络目录"), source.server(), false, () -> {
            host.library().scanNetworkDirectory(source.id());
            host.navigate(MainActivity.LIBRARY);
        });
        boolean offline=OfflineMusic.cacheOnly(host,source.id());
        sheet.option(UiStrings.t(offline?"允许在线播放":"仅播放已缓存歌曲"),
                UiStrings.t("只影响此目录的音频读取，仍可手动下载和浏览目录"),false,
                ()->{OfflineMusic.setCacheOnly(host,source.id(),!offline);actions(source);});
        sheet.option(UiStrings.t("移除此网络目录"), "", false, () -> host.confirm(
                UiStrings.t("移除此网络目录"), UiStrings.t("将移除这个目录的曲库记录、登录信息和离线缓存，不影响服务器文件。"), () ->
                        host.library().removeNetworkDirectory(source.id(), removed -> {
                            if (host.closed()) return;
                            if (removed) saved();
                            else host.toast(UiStrings.t("无法移除网络目录"));
                        })));
        if (source.connection().cloud() || source.connection().musicServer())
            sheet.option(UiStrings.t("退出此账号"),UiStrings.t("移除该账号关联的全部本机目录和缓存"),false,()->signOut(source));
        present(sheet);
    }

    private void signOut(NetworkMusicSource.Saved source) {
        try {
            var target=source.connection();
            java.util.ArrayList<String> ids=new java.util.ArrayList<>();
            for(var item:NetworkMusicSource.list(host)){
                var c=item.connection();
                if(target.protocol().equals(c.protocol()) && target.endpoint().equals(c.endpoint())
                        && target.user().equals(c.user())) ids.add(item.id());
            }
            host.confirm(UiStrings.t("退出此账号"),source.server()+" · "+UiStrings.f("将移除 %1$s 个目录及其登录信息和离线缓存，服务器文件保持原样。",ids.size()),
                    ()->removeAccount(ids,0));
        }catch(Exception unavailable){host.toast(UiStrings.t("无法读取已保存的网络目录"));}
    }

    private void removeAccount(List<String> ids,int index){
        if(index>=ids.size()){if(!host.closed())saved();return;}
        host.library().removeNetworkDirectory(ids.get(index),ok->{
            if(ok)removeAccount(ids,index+1);
            else if(!host.closed())host.toast(UiStrings.t("部分目录未能移除，请重试"));
        });
    }

    private static String connectionError(Exception failure) {
        if (failure instanceof MediaHttp.Busy) return UiStrings.t("服务繁忙，请稍后再试");
        return failure instanceof NetworkMusicTransport.TransportFailure ? failure.getMessage()
                : UiStrings.t("无法读取网络目录，请检查连接");
    }

    void present(PlayerSheet sheet) {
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
