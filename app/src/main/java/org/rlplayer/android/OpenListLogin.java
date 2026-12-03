package org.rlplayer.android;

import android.content.Intent;
import android.net.Uri;
import android.text.InputType;
import android.text.method.PasswordTransformationMethod;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.TextView;
import java.util.LinkedHashMap;
import org.json.JSONObject;

final class OpenListLogin {
    static void grantInput(EditText box){
        box.setSingleLine(false);
        box.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_VARIATION_PASSWORD | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        box.setTransformationMethod(PasswordTransformationMethod.getInstance());
        box.setHorizontallyScrolling(false);
        box.setMaxLines(4);
        box.setSaveEnabled(false);
        box.setSaveFromParentEnabled(false);
        box.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        box.setImeOptions(box.getImeOptions() | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
    }
    private final MainActivity host;
    private final NetworkMusicFolders folders;
    OpenListLogin(MainActivity host,NetworkMusicFolders folders){this.host=host;this.folders=folders;}
    void choose(){
        if(!OpenListBridge.available){
            host.toast(UiStrings.t("此安装包未包含其他网盘组件"));
            return;
        }
        PlayerSheet providers=new PlayerSheet(host,UiStrings.t("其他网盘"));
        for(var v:OpenListTransport.vendors)
            providers.option(v.title(),UiStrings.t(v.driver().isEmpty()?"使用已有 OpenList 服务器":
                    v.grant()?"OpenList 在线授权或官方接口":"官方接口或自建 OpenList"),false,()->modes(v));
        providers.option(UiStrings.t("开源许可"),"OpenList · AGPL-3.0",false,()->{
            String[] files={"NOTICE.txt","LICENSE","dependencies.txt"};
            host.dialog().setTitle("OpenList").setItems(new String[]{UiStrings.t("组件来源"),"AGPL-3.0",UiStrings.t("第三方许可")},
                    (dialog,i)->notice(files[i])).show();
        });
        folders.present(providers);
    }
    private void notice(String file){
        try(var in=host.getAssets().open("licenses/openlist/"+file)){
            String text=new String(MediaHttp.bounded(in,2*1024*1024),java.nio.charset.StandardCharsets.UTF_8);
            String[] sections=text.split("(?m)^==== ");
            if(sections.length==1)host.dialog().setTitle("OpenList").setMessage(text).setPositiveButton(UiStrings.t("关闭"),null).show();
            else{
                String[] titles=new String[sections.length];
                for(int i=0;i<titles.length;i++)titles[i]=sections[i].split("\\n",2)[0].replace(" ====","");
                host.dialog().setTitle(UiStrings.t("第三方许可")).setItems(titles,(d,i)->
                        host.dialog().setTitle(titles[i]).setMessage(sections[i]).setPositiveButton(UiStrings.t("关闭"),null).show()).show();
            }
        }catch(java.io.IOException error){host.toast(UiStrings.t("无法读取许可文件"));}
    }
    private void modes(OpenListTransport.Vendor v){
        PlayerSheet modes=new PlayerSheet(host,v.title());
        if(v.grant())modes.option(UiStrings.t("OpenList 在线授权"),UiStrings.t("使用公共应用参数，在手机上登录授权"),false,()->form(v,0));
        if(!v.driver().isEmpty())modes.option(UiStrings.t("使用自己的开放平台应用"),UiStrings.t("需已获该网盘官方接口权限"),false,()->form(v,1));
        modes.option(UiStrings.t("连接自己的 OpenList 服务器"),UiStrings.t("服务器需已挂载该网盘，支持只读账户"),false,()->form(v,2));
        folders.present(modes);
    }
    private EditText field(PlayerSheet pane,String label,boolean secret){
        host.hint(pane.body,label);
        EditText box=host.ui().input(label);
        box.setContentDescription(label);
        box.setSingleLine(true);
        box.setSaveEnabled(false);
        box.setImportantForAutofill(android.view.View.IMPORTANT_FOR_AUTOFILL_NO);
        box.setInputType(InputType.TYPE_CLASS_TEXT | (secret?InputType.TYPE_TEXT_VARIATION_PASSWORD:InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS));
        pane.body.addView(box,host.ui().size(-1,-2));
        return box;
    }
    private void form(OpenListTransport.Vendor v,int mode){
        PlayerSheet sheet=new PlayerSheet(host,v.title());
        host.hint(sheet.body,UiStrings.t(mode==0?"在 OpenList 官网选择对应网盘，使用其提供的应用参数授权。续期可能经过 OpenList。":
                mode==1?"填写自己有权使用的开放平台应用资料。授权范围应限于读取文件。":
                "填写可信的 OpenList 地址和已挂载网盘的路径。登录信息会发送到该地址。"));
        if(mode==0)sheet.keepOpenOption(UiStrings.t("打开 OpenList 授权页"),"api.oplist.org",false,()->{
            try{host.startActivity(new Intent(Intent.ACTION_VIEW,Uri.parse(BaiduMusicTransport.AUTHORIZE)));}
            catch(android.content.ActivityNotFoundException e){host.toast(UiStrings.t("请在浏览器打开 api.oplist.org"));}
        });
        if(mode==0)host.hint(sheet.body,UiStrings.t("可粘贴整段授权结果、含结果的 OpenList 官方链接，或单独的刷新令牌。"));
        if(mode==0&&"115".equals(v.id()))host.hint(sheet.body,
                UiStrings.t("115 需要刷新令牌和访问令牌。完整结果已包含两项时，访问令牌可留空。也可以分开填写。"));
        EditText label=field(sheet,UiStrings.t("网盘名称（可选）"),false);
        EditText root=mode==2?field(sheet,UiStrings.t("挂载目录，例如 /音乐"),false):null;
        LinkedHashMap<String,EditText> inputs=new LinkedHashMap<>();
        for(String raw:OpenListTransport.fields(v,mode).split(" ")){
            String k=raw.replace("?","");
            String name=switch(k){
                case "client_id","ClientID","app_id" -> "应用 ID";
                case "client_secret","ClientSecret","app_secret" -> "应用密钥";
                case "access_token" -> "访问令牌";
                case "refresh_token" -> mode==0?"刷新令牌或授权结果":"刷新令牌";
                case "url" -> "服务器地址";
                case "username" -> "用户名";
                case "password" -> "密码";
                case "otp_code" -> "一次性验证码";
                case "meta_password" -> "目录密码";
                case "tenant" -> "组织租户";
                case "region" -> "区域（global / cn / us / de）";
                case "drive_type" -> "空间（resource / backup）";
                case "redirect_uri" -> "回调地址";
                case "device_id" -> "授权设备 ID";
                case "sign_key" -> "签名密钥";
                case "channel_id" -> "渠道 ID";
                case "owner_msisdn" -> "归属手机号";
                default -> k;
            };
            boolean secret=k.toLowerCase(java.util.Locale.ROOT).matches(".*(secret|token|password|otp|key|device_id|msisdn).*");
            EditText box=field(sheet,UiStrings.t(name)+(raw.startsWith("?")?UiStrings.t("（可选）"):""),secret);
            if(mode==0&&"refresh_token".equals(k))grantInput(box);
            inputs.put(k,box);
        }
        host.hint(sheet.body,UiStrings.t("登录信息加密保存在手机上。退出此账号会移除本机登录信息和离线歌曲。"));
        TextView status=host.ui().label("",13,host.ui().muted,false);
        sheet.body.addView(status);
        sheet.keepOpenOption(UiStrings.t("验证授权并选择目录"),"",false,()->{
            try{
                JSONObject data=new JSONObject();
                for(var e:inputs.entrySet())data.put(e.getKey(),e.getValue().getText().toString());
                var account=OpenListTransport.account(v,mode,label.getText().toString(),
                        root==null?"":root.getText().toString().trim(),data);
                status.setText(UiStrings.t("正在验证网盘授权…"));
                folders.connect(sheet,status,()->account);
            }catch(Exception invalid){
                status.setText(invalid instanceof NetworkMusicTransport.TransportFailure ?
                        invalid.getMessage():UiStrings.t("请检查地址及必填项目"));
            }
        });
        folders.present(sheet);
    }
}
