package org.rlplayer.android;

import android.content.Context;
import android.content.SharedPreferences;
import android.widget.EditText;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Only the two EQ layers travel between banks. Output, gain, filters and routing stay with the destination. */
final class EqSlots {
    static final int COUNT = 8;
    private static final String[] KEYS={"eq","eqPreampDb","headphoneEq"};
    private final SharedPreferences storage;
    EqSlots(Context context) { storage=context.getSharedPreferences("equalizer-slots",Context.MODE_PRIVATE); }
    private static String key(int slot) {
        if(slot<0 || slot>=COUNT)throw new IllegalArgumentException();
        return "eq"+slot;
    }
    boolean has(int i) { return !title(i).isEmpty() && storage.contains(key(i)); }
    String source(int i) { return storage.getString(key(i)+"_src", "custom"); }
    void save(int slot, String label, JSONObject effects, String src) throws JSONException {
        save(slot, label, effects);
        storage.edit().putString(key(slot)+"_src", src == null || src.isEmpty() ? "custom" : src).commit();
    }
    JSONObject readRaw(int slot) throws JSONException {
        String raw = storage.getString(key(slot), "");
        return raw.isEmpty() ? null : new JSONObject(raw);
    }
    String title(int i) { return storage.getString(key(i)+"_name",""); }
    private static String name(String label) {
        label=label.trim();
        if(label.isEmpty() || label.length()>80)throw new IllegalArgumentException(UiStrings.t("请输入 1 到 80 个字的名称"));
        return label;
    }
    void save(int slot,String label,JSONObject effects)throws JSONException {
        JSONObject eq=combine(new JSONObject(),effects);
        if(!storage.edit().putString(key(slot),eq.toString()).putString(key(slot)+"_name",name(label)).commit())
            throw new IllegalStateException();
    }
    void rename(int slot,String label){
        if(!storage.contains(key(slot)))throw new IllegalStateException();
        if(!storage.edit().putString(key(slot)+"_name",name(label)).commit())throw new IllegalStateException();
    }
    boolean remove(int slot){return storage.edit().remove(key(slot)).remove(key(slot)+"_name").remove(key(slot)+"_src").commit();}
    JSONObject load(int slot,JSONObject dest)throws JSONException{
        return combine(dest,new JSONObject(storage.getString(key(slot),"")));
    }
    private static JSONObject combine(JSONObject dest, JSONObject source)throws JSONException {
        JSONObject out=new JSONObject(dest.toString());
        for(String k:KEYS) {
            out.remove(k);
            if(source.has(k))out.put(k,source.get(k));
        }
        layer(out);
        if(out.has("headphoneEq"))layer(out.getJSONObject("headphoneEq"));
        EqPresetText.nativeGain(dest.optDouble("volumeDb",0),dest.optDouble("headroomDb",0),out.optDouble("eqPreampDb",0));
        return out;
    }
    private static void layer(JSONObject o)throws JSONException {
        EqPresetText.nativeGain(0,0,o.has("eqPreampDb")?o.getDouble("eqPreampDb"):0);
        if(!o.has("eq"))return;
        JSONArray eq=o.getJSONArray("eq");
        if(eq.length()>20)throw new IllegalArgumentException();
        for(int i=0;i<eq.length();i++){
            JSONObject b=eq.getJSONObject(i);
            EqPresetText.typeCode(b.optString("type","PK"));
            double f=b.getDouble("hz"),q=b.getDouble("q"),g=b.getDouble("db");
            if(!(f>=10 && f<=20000 && q>=0.1 && q<=20 && Math.abs(g)<=24))throw new IllegalArgumentException();
        }
    }
    static void show(MainActivity host,int bank) {
        EqSlots store=new EqSlots(host);
        String[] labels=new String[COUNT];
        for(int i=0;i<labels.length;i++)
            labels[i]=(i+1)+"  ·  "+(store.title(i).isEmpty()?UiStrings.t("空位"):store.title(i));
        host.dialog().setTitle(UiStrings.t("均衡器预设库")+" · "+host.bankLabel(bank)).setItems(labels,(d,i)->{
            if(store.title(i).isEmpty()){store.edit(host,bank,i,false);return;}
            String[] items={UiStrings.t("载入到当前组"),UiStrings.t("覆盖预设"),UiStrings.t("重命名"),UiStrings.t("删除预设")};
            host.dialog().setTitle(labels[i]).setItems(items,(dialog,op)->{
                switch(op){
                    case 0 -> host.confirm(items[0],host.bankLabel(bank)+" · "+UiStrings.t("只替换均衡器和前级"),()->{
                        try {
                            StudioBank target=host.studioSettings(bank);
                            host.saveImportedBank(bank,target.withPcm(target.multiplier,target.preset,store.load(i,target.effects)));
                        } catch(Exception invalid){host.toast(UiStrings.t("预设无效或总增益超出范围"));}
                    });
                    case 1,2 -> store.edit(host,bank,i,op==2);
                    case 3 -> host.confirm(items[3],labels[i],()->{
                        if(!store.remove(i))host.toast(UiStrings.t("无法删除预设"));
                        show(host,bank);
                    });
                }
            }).show();
        }).show();
    }
    private void edit(MainActivity host,int bank,int slot,boolean rename) {
        EditText field=host.ui().input(UiStrings.t("预设名称"));
        field.setText(title(slot).isEmpty()?host.bankLabel(bank):title(slot));
        host.dialog().setTitle(UiStrings.t(rename?"重命名":title(slot).isEmpty()?"保存均衡器":"覆盖预设"))
                .setView(field).setNegativeButton(UiStrings.t("取消"),null)
                .setPositiveButton(UiStrings.t("保存"),(d,n)->{
                    try{
                        String label=name(field.getText().toString());
                        if(rename)rename(slot,label);else save(slot,label,host.studioSettings(bank).effects);
                        show(host,bank);
                    }catch(Exception invalid){host.toast(UiStrings.t("请检查名称和均衡器参数"));}
                }).show();
    }
}
