package research.vsr.probe;

import android.app.Activity;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.widget.TextView;
import com.google.android.gms.common.ConnectionResult;
import com.google.android.gms.common.GoogleApiAvailability;
import com.google.android.gms.common.api.ApiException;
import com.google.android.gms.tasks.Task;
import com.google.android.gms.media.effect.enhancement.Enhancement;
import com.google.android.gms.media.effect.enhancement.EnhancementClient;
import org.json.JSONObject;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;
import java.util.regex.Pattern;

public class InstallProbe extends Activity {
    private static final String TAG="InstallProbe";
    private static final Pattern ID=Pattern.compile("[0-9a-f]{32}");
    private static final long WATCHDOG=110000L, POLL=3000L;
    private Handler h; private TextView status; private String runId; private boolean optIn;
    private File ev, term; private boolean active, terminal, termWritten, installRequested, verifying, pollInFlight;
    private long start, seq; private String gms="unknown"; private EnhancementClient client;

    protected void onCreate(Bundle b){
        super.onCreate(b);
        h=new Handler(Looper.getMainLooper());
        status=new TextView(this); status.setTextSize(16f); status.setPadding(24,24,24,24); setContentView(status);
        String id=getIntent().getStringExtra("runId");
        if(id==null||!ID.matcher(id).matches()){status.setText("INVALID_RUNID");return;}
        runId=id; optIn=getIntent().getBooleanExtra("install",false);
        ev=new File(getFilesDir(),runId+".jsonl"); term=new File(getFilesDir(),runId+".terminal.json");
        try{if(term.exists()||!ev.createNewFile()){status.setText("ALREADY_USED");return;}}catch(Exception e){status.setText("ALREADY_USED");return;}
        active=true; start=SystemClock.elapsedRealtime(); seq=0;
        try{gms=getPackageManager().getPackageInfo("com.google.android.gms",0).versionName;}catch(Exception e){gms="unknown";}
        JSONObject init=new JSONObject(); try{init.put("model",Build.MODEL);init.put("sdkInt",Build.VERSION.SDK_INT);init.put("sdkRelease",Build.VERSION.RELEASE);init.put("gmsVersion",gms);init.put("optIn",optIn);}catch(Exception e){}
        append("START",init); status.setText("RUNNING");
        h.postDelayed(watchdog,WATCHDOG); h.post(this::begin);
    }

    private void begin(){
        try{
            int avail=GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(this);
            JSONObject d=detail("code",avail); try{d.put("description",GoogleApiAvailability.getInstance().getErrorString(avail));}catch(Exception e){}
            append("GMS_AVAILABILITY",d);
            if(avail!=ConnectionResult.SUCCESS){finish("GMS_UNAVAILABLE",d);return;}
            client=Enhancement.getClient(this);
            client.isDeviceSupported().addOnSuccessListener(s->h.post(()->{
                if(terminal)return;
                try{
                    append("DEVICE_SUPPORTED",detail("value",Boolean.TRUE.equals(s)));
                    if(!Boolean.TRUE.equals(s)){finish("DEVICE_NOT_SUPPORTED",detail("value",false));return;}
                    queryInstalled(b->{if(b){ready();}else if(!optIn){finish("MODULE_NOT_READY",detail("value",b));}else{requestInstall();}},
                        e->finish("MODULE_CHECK_FAILED",api(e)));
                }catch(Exception e){appendApi("DEVICE_SUPPORTED_CALLBACK_EXCEPTION",e);finish("DEVICE_CHECK_FAILED",api(e));}
            })).addOnFailureListener(e->h.post(()->{if(terminal)return;appendApi("DEVICE_SUPPORTED_FAILURE",e);finish("DEVICE_CHECK_FAILED",api(e));}));
        }catch(Exception e){appendApi("BEGIN_EXCEPTION",e);finish("DEVICE_CHECK_FAILED",api(e));}
    }

    private void queryInstalled(Consumer<Boolean> ok, Consumer<Exception> bad){
        if(terminal||pollInFlight)return;
        pollInFlight=true; append("IS_MODULE_INSTALLED_START",null);
        try{
            client.isModuleInstalled()
              .addOnSuccessListener(b->h.post(()->{pollInFlight=false;if(terminal)return;append("IS_MODULE_INSTALLED_RESULT",detail("value",b));ok.accept(Boolean.TRUE.equals(b));}))
              .addOnFailureListener(e->h.post(()->{pollInFlight=false;if(terminal)return;appendApi("IS_MODULE_INSTALLED_FAILURE",e);bad.accept(e);}));
        }catch(Exception e){pollInFlight=false;if(terminal)return;appendApi("IS_MODULE_INSTALLED_CALL_EXCEPTION",e);bad.accept(e);}
    }

    private final Runnable pollRunnable=new Runnable(){
        public void run(){
            if(terminal||verifying)return;
            h.removeCallbacks(this);
            if(pollInFlight){h.postDelayed(this,POLL);return;}
            queryInstalled(b->{if(b)ready();else{h.removeCallbacks(this);h.postDelayed(this,POLL);}},
                e->{h.removeCallbacks(this);h.postDelayed(this,POLL);});
        }
    };

    private void requestInstall(){
        if(installRequested||terminal)return; installRequested=true; append("INSTALL_REQUEST",null);
        h.removeCallbacks(pollRunnable); h.postDelayed(pollRunnable,POLL);
        try{
            Task<Boolean> t=client.installModule(new EnhancementClient.InstallStatusCallback(){
                public void onError(String s){h.post(()->{if(terminal)return;JSONObject d=detail("error",s);append("CB_ON_ERROR",d);h.removeCallbacks(pollRunnable);verifying=true;finalVerify("INSTALL_CALLBACK_ERROR",d);});}
                public void onCancelled(){h.post(()->{if(terminal)return;append("CB_ON_CANCELLED",null);h.removeCallbacks(pollRunnable);verifying=true;finalVerify("INSTALL_CANCELLED",null);});}
                public void onDownloadProgressUpdate(int p){h.post(()->{if(terminal)return;append("CB_DOWNLOAD_PROGRESS",detail("value",p));});}
                public void onDownloadPending(){h.post(()->{if(terminal)return;append("CB_DOWNLOAD_PENDING",null);});}
                public void onDownloadStart(){h.post(()->{if(terminal)return;append("CB_DOWNLOAD_START",null);});}
                public void onDownloadPaused(){h.post(()->{if(terminal)return;append("CB_DOWNLOAD_PAUSED",null);});}
                public void onDownloadComplete(){h.post(()->{if(terminal)return;append("CB_DOWNLOAD_COMPLETE",null);});}
                public void onInstalled(){h.post(()->{if(terminal)return;append("CB_ON_INSTALLED",null);if(!verifying){h.removeCallbacks(pollRunnable);h.post(pollRunnable);}});	}
            });
            t.addOnSuccessListener(b->h.post(()->{if(terminal)return;append("INSTALL_TASK_SUCCESS",detail("value",Boolean.TRUE.equals(b)));}));
            t.addOnFailureListener(e->h.post(()->{if(terminal)return;appendApi("INSTALL_TASK_FAILURE",e);h.removeCallbacks(pollRunnable);verifying=true;finalVerify("INSTALL_FAILED",api(e));}));
        }catch(Exception e){if(terminal)return;appendApi("INSTALL_CALL_EXCEPTION",e);h.removeCallbacks(pollRunnable);verifying=true;finalVerify("INSTALL_EXCEPTION",api(e));}
    }

    private void finalVerify(String fail, JSONObject cause){
        if(terminal)return;
        if(pollInFlight){h.postDelayed(()->finalVerify(fail,cause),150);return;}
        queryInstalled(b->{if(b)ready();else finish(fail,cause);},e->finish(fail,merge(cause,api(e))));
    }

    private final Runnable watchdog=()->{if(terminal)return;append("WATCHDOG",null);finish("TIMEOUT_INCONCLUSIVE",detail("reason","110s hard watchdog"));};

    private void ready(){JSONObject d=new JSONObject();try{d.put("note","playback untested");d.put("verifiedBy","isModuleInstalled");}catch(Exception e){}finish("MODULE_READY",d);}

    private void finish(String state,JSONObject detail){
        if(terminal)return; terminal=true; h.removeCallbacksAndMessages(null);
        append("TERMINAL_"+state,detail); termWritten=true; writeTerm(build(state,detail)); status.setText(state);
    }

    protected void onDestroy(){
        super.onDestroy();
        if(active&&!terminal){terminal=true;h.removeCallbacksAndMessages(null);append("DESTROYED_EARLY",null);termWritten=true;writeTerm(build("INCOMPLETE",detail("reason","onDestroy before terminal")));}
        termWritten=true; h.removeCallbacksAndMessages(null);
    }

    private JSONObject build(String state,JSONObject detail){
        JSONObject t=new JSONObject();
        try{t.put("runId",runId);t.put("state",state);t.put("offsetMs",SystemClock.elapsedRealtime()-start);t.put("model",Build.MODEL);t.put("sdkInt",Build.VERSION.SDK_INT);t.put("sdkRelease",Build.VERSION.RELEASE);t.put("gmsVersion",gms);t.put("optIn",optIn);t.put("detail",detail==null?new JSONObject():detail);}catch(Exception e){}
        return t;
    }

    private void writeTerm(JSONObject t){
        File tmp=new File(getFilesDir(),runId+".terminal.json.tmp");
        try{
            try(FileOutputStream f=new FileOutputStream(tmp)){f.write(t.toString().getBytes(StandardCharsets.UTF_8));f.flush();}
            if(!tmp.renameTo(term)){if(tmp.exists())tmp.delete();}
        }catch(IOException e){Log.e(TAG,"terminal write failed",e);}
    }

    private void append(String name,JSONObject detail){
        if(termWritten)return;
        long off=SystemClock.elapsedRealtime()-start;
        try{
            JSONObject e=new JSONObject(); e.put("seq",++seq); e.put("offsetMs",off); e.put("event",name); if(detail!=null)e.put("detail",detail);
            try(FileOutputStream f=new FileOutputStream(ev,true)){f.write((e.toString()+"\n").getBytes(StandardCharsets.UTF_8));}
        }catch(Exception ex){Log.e(TAG,"event write failed",ex);}
    }

    private JSONObject detail(String k,int v){JSONObject j=new JSONObject();try{j.put(k,v);}catch(Exception e){}return j;}
    private JSONObject detail(String k,boolean v){JSONObject j=new JSONObject();try{j.put(k,v);}catch(Exception e){}return j;}
    private JSONObject detail(String k,String v){JSONObject j=new JSONObject();try{j.put(k,v);}catch(Exception e){}return j;}
    private JSONObject api(Exception e){
        JSONObject j=new JSONObject();
        try{
            j.put("exceptionType",e==null?JSONObject.NULL:e.getClass().getName());
            if(e instanceof ApiException){ApiException a=(ApiException)e;j.put("statusCode",a.getStatusCode());String m=a.getStatusMessage();j.put("description",m==null?JSONObject.NULL:m);}
            else{j.put("message",e==null?JSONObject.NULL:e.getMessage());}
        }catch(Exception x){}
        return j;
    }
    private void appendApi(String name,Exception e){append(name,api(e));}
    private JSONObject merge(JSONObject a,JSONObject b){
        JSONObject j=new JSONObject();
        try{if(a!=null)a.keys().forEachRemaining(k->{try{j.put(k,a.get(k));}catch(Exception x){}});if(b!=null)b.keys().forEachRemaining(k->{try{j.put(k,b.get(k));}catch(Exception x){}});}catch(Exception x){}
        return j;
    }
}
