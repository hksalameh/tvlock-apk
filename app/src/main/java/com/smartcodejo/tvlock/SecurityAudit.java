package com.smartcodejo.tvlock;

import android.content.Context;
import android.util.AtomicFile;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import org.json.JSONArray;
import org.json.JSONObject;

/** Local bounded security-event journal; only fixed event codes, never secrets. */
final class SecurityAudit {
    private static final int LIMIT=2000, PAGE=100;
    private SecurityAudit(){}
    private static AtomicFile file(Context c){
        return new AtomicFile(new File(c.getApplicationContext().getFilesDir(),"security-audit-v1.json"));
    }
    private static JSONArray load(AtomicFile f) throws Exception {
        try { return new JSONArray(new String(f.readFully(), StandardCharsets.UTF_8)); }
        catch(java.io.FileNotFoundException e){ return new JSONArray(); }
    }
    static void fromEvent(Context c,String msg){
        String code=null;
        if(msg.equals("فتح القفل بالـPIN")) code="PIN_UNLOCK";
        else if(msg.equals("PIN غلط على شاشة القفل")) code="PIN_REJECTED";
        else if(msg.contains("3 محاولات PIN غلط")) code="PIN_REJECTED_THRESHOLD";
        else if(msg.contains("استُخدم زر الطوارئ")) code="EMERGENCY_UNLOCK";
        else if(msg.contains("محاولة طوارئ مرفوضة")) code="EMERGENCY_REJECTED";
        else if(msg.contains("محاولة حذف التطبيق")) code="UNINSTALL_ATTEMPT";
        else if(msg.contains("محاولة فتح الإعدادات/المثبّت")) code="SETTINGS_ATTEMPT";
        else if(msg.equals("PIN غلط في شاشة الحماية")) code="ADMIN_PIN_REJECTED";
        else if(msg.startsWith("PIN صحيح:")) code="ADMIN_PIN_ACCEPTED";
        else if(msg.equals("Accessibility شغّالة")) code="GUARD_CONNECTED";
        else if(msg.contains("Accessibility انطفأت")) code="GUARD_DISCONNECTED";
        if(code!=null) add(c,code);
    }
    static synchronized void add(Context c,String code){
        AtomicFile f=file(c);
        FileOutputStream out=null;
        try {
            JSONArray a=load(f);
            long id=a.length()==0?1L:a.getJSONObject(a.length()-1).getLong("id")+1L;
            JSONObject e=new JSONObject().put("id",id).put("ts",System.currentTimeMillis()).put("event",code);
            JSONArray b=new JSONArray();
            for(int i=Math.max(0,a.length()-LIMIT+1);i<a.length();i++) b.put(a.getJSONObject(i));
            b.put(e);
            out=f.startWrite();
            out.write(b.toString().getBytes(StandardCharsets.UTF_8));
            f.finishWrite(out);
        } catch(Exception ex){ if(out!=null) f.failWrite(out); }
    }
    static synchronized String read(Context c,long after){
        try {
            JSONArray a=load(file(c)), page=new JSONArray();
            long oldest=a.length()==0?0L:a.getJSONObject(0).getLong("id");
            long latest=a.length()==0?0L:a.getJSONObject(a.length()-1).getLong("id");
            for(int i=0;i<a.length()&&page.length()<PAGE;i++){
                JSONObject e=a.getJSONObject(i);
                if(e.getLong("id")>after) page.put(e);
            }
            long last=page.length()==0?after:page.getJSONObject(page.length()-1).getLong("id");
            return new JSONObject().put("schema",1).put("oldest",oldest).put("latest",latest)
                .put("gap",oldest>0 && (after<oldest-1 || after>latest))
                .put("more",last<latest).put("events",page).toString();
        }catch(Exception e){return "{\"schema\":1,\"error\":\"journal_unavailable\"}";}
    }
}
