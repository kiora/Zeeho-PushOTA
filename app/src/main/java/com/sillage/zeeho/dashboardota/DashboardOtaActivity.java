package com.sillage.zeeho.dashboardota;

import android.content.*;
import android.net.Uri;
import android.net.wifi.p2p.*;
import android.os.*;
import android.provider.Settings;
import android.view.*;
import android.widget.*;
import com.sillage.zeeho.AssistantUi;
import com.sillage.zeeho.push.wifi.CarP2p;
import com.sillage.zeeho.push.wifi.P2pAccess;
import com.google.android.material.button.MaterialButton;
import java.util.*;

public final class DashboardOtaActivity extends AssistantUi {
    private final Handler main=new Handler(Looper.getMainLooper());
    private DashboardOtaService service;
    private boolean bound, started;
    private Uri pendingImport;
    private CarP2p p2p;
    private P2pAccess access;
    private TextView packageInfo, status, network, progress, logs;
    private EditText host;
    private TextView detail,validation;
    private ProgressBar bar;
    private MaterialButton more, wlan, logToggle;
    private static final int PICK=4701;
    private String shownSha="";
    private boolean inline;
    private LinearLayout peers;
    private MaterialButton clearHistoryButton;
    private MaterialButton pick, recheck, probe, scan, disconnect, push, cancel;
    private final Runnable refresh=new Runnable(){public void run(){render();if(started)main.postDelayed(this,400);}};
    @Override protected void onActivityResult(int code,int result,Intent data){
        super.onActivityResult(code,result,data);
        if(result!=RESULT_OK || data==null || data.getData()==null)return;
        Uri uri=data.getData();
        if(code==PICK){if(service==null)pendingImport=uri;else run(DashboardOtaService.IMPORT,uri);}
    }
    private void choose(){
        Intent i=new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
        try{startActivityForResult(i,PICK);}
        catch(ActivityNotFoundException ex){message("未找到文件管理器");}
    }
    private final ServiceConnection connection=new ServiceConnection(){
        public void onServiceConnected(ComponentName name,IBinder binder){service=((DashboardOtaService.LocalBinder)binder).service();render();if(pendingImport!=null){Uri uri=pendingImport;pendingImport=null;run(DashboardOtaService.IMPORT,uri);}}
        public void onServiceDisconnected(ComponentName name){service=null;}
    };
    @Override protected void onCreate(Bundle state){
        super.onCreate(state);
        inline=getResources().getConfiguration().screenWidthDp>=350 &&
                getResources().getConfiguration().fontScale<=1.2f;
        header("仪表更新","选择固件并校验，确认后再发送");
        LinearLayout box=card("固件",null);
        LinearLayout row=pair(box);
        pick=addButton(row,"选择文件",()->choose());
        recheck=addButton(row,"重新预检",()->run(DashboardOtaService.IMPORT,null));
        packageInfo=addText(box,"请选择 BIN 或 ZIP 固件");
        packageInfo.setTextIsSelectable(true);
        validation=addText(box,"");validation.setVisibility(View.GONE);
        more=addButton(box,"查看校验详情",()->toggle(detail,more,"校验详情"));
        detail=addText(box,"");
        detail.setTextIsSelectable(true);detail.setTextSize(13);detail.setVisibility(View.GONE);
        more.setVisibility(View.GONE);
        box=card("连接仪表","可连接车辆 Wi-Fi，或扫描 Wi-Fi Direct 设备");
        row=pair(box);
        wlan=addButton(row,"系统 Wi-Fi",()->{try{startActivity(new Intent(Settings.ACTION_WIFI_SETTINGS));}catch(RuntimeException e){message("无法打开 Wi-Fi 设置");}});
        scan=addButton(row,"扫描仪表",()->access.run(()->{if(ensureP2p())p2p.scan();}));
        peers=column();box.addView(peers,new LinearLayout.LayoutParams(-1,-2));
        disconnect=addButton(box,"断开 Wi-Fi Direct",()->{if(p2p!=null)p2p.disconnect();});
        disconnect.setVisibility(View.GONE);
        host=new EditText(this);host.setSingleLine(true);host.setTextColor(colors.ink);
        host.setInputType(android.text.InputType.TYPE_CLASS_PHONE);
        host.setText(getSharedPreferences("ota29",0).getString("host",HostGuard.DEFAULT_HOST));
        host.setContentDescription("仪表 IP 地址");host.setTextSize(16);
        row=pair(box);cell(row,host);probe=addButton(row,"检测连接",()->run(DashboardOtaService.PROBE,null));
        network=addText(box,"未检测连接");
        box=card(null,null);
        push=addButton(box,"开始更新",this::confirmPush);
        push.setTextColor(colors.onPrimary);
        push.setBackgroundTintList(android.content.res.ColorStateList.valueOf(colors.primary));
        status=addText(box,"等待选择固件");
        bar=new ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal);
        bar.setMax(1000);bar.setVisibility(View.GONE);box.addView(bar,new LinearLayout.LayoutParams(-1,dp(10)));
        progress=addText(box,"");progress.setVisibility(View.GONE);
        cancel=addButton(box,"停止手机任务",()->new android.app.AlertDialog.Builder(this)
            .setTitle("停止手机任务？").setMessage("停止手机任务不会撤回已发送的更新指令。更新期间请勿断电。")
            .setNegativeButton("继续",null).setPositiveButton("停止",(d,w)->{if(service!=null)service.cancel();}).show());
        cancel.setVisibility(View.GONE);
        box=card("运行记录",null);
        row=pair(box);
        clearHistoryButton=addButton(row,"清除记录",this::clearHistory);
        logToggle=addButton(box,"查看运行记录",()->{toggle(logs,logToggle,"运行记录");render();});
        logs=addText(box,"");logs.setTextIsSelectable(true);logs.setTextSize(13);logs.setVisibility(View.GONE);
        access=new P2pAccess(this,line->network.setText(line));render();
    }
    private void toggle(TextView t,MaterialButton b,String what){
        boolean show=t.getVisibility()!=View.VISIBLE;
        t.setVisibility(show?View.VISIBLE:View.GONE);
        b.setText((show?"收起":"查看")+what);
    }
    private LinearLayout pair(LinearLayout parent){
        LinearLayout row=column();
        row.setOrientation(inline?LinearLayout.HORIZONTAL:LinearLayout.VERTICAL);
        row.setGravity(Gravity.CENTER_VERTICAL);parent.addView(row,new LinearLayout.LayoutParams(-1,-2));return row;
    }
    private void cell(LinearLayout parent,View v){
        boolean row=parent.getOrientation()==LinearLayout.HORIZONTAL;
        LinearLayout.LayoutParams p=row?new LinearLayout.LayoutParams(0,-2,1):new LinearLayout.LayoutParams(-1,-2);
        if(row&&parent.getChildCount()>0)p.setMarginStart(dp(8));
        p.topMargin=dp(4);parent.addView(v,p);
    }
    private MaterialButton addButton(LinearLayout parent,String text,Runnable r){
        MaterialButton b=button(text,r);b.setTextColor(colors.ink);b.setTextSize(15);
        b.setBackgroundTintList(android.content.res.ColorStateList.valueOf(colors.tint));
        b.setPadding(dp(8),dp(10),dp(8),dp(10));b.setMinHeight(dp(48));b.setSingleLine(false);
        cell(parent,b);return b;
    }
    private TextView addText(LinearLayout parent,String text){
        TextView t=label(text,14,colors.ink,false);t.setPadding(0,dp(8),0,dp(6));
        t.setLineSpacing(dp(3),1f);parent.addView(t,new LinearLayout.LayoutParams(-1,-2));return t;
    }
    private static void show(TextView t,String value){if(!android.text.TextUtils.equals(t.getText(),value))t.setText(value);}
    private static String route(boolean zip){
        return zip ? "ZIP 已校验，将通过 10950 发送"
                : "优先通过 10086 发送 BIN；仅当发送前连接不上 10086，才自动打包为 update.zip，经 10950 发送。";
    }
    private String address(){
        String h=NetworkAddress.requirePrivateIpv4(host.getText().toString());
        return h;
    }
    private boolean ensureP2p(){
        if(p2p!=null)return true;
        try{p2p=new CarP2p(this,main,new CarP2p.Listener(){
            public void onLine(String line){if(started)network.setText(line);}
            public void onPeers(List<WifiP2pDevice> devices){
                if(!started)return;peers.removeAllViews();
                boolean busy=service!=null&&service.snapshot().busy;
                for(WifiP2pDevice device:devices){MaterialButton b=addButton(peers,"连接 "+(device.deviceName==null?"未命名设备":device.deviceName),()->{if(service!=null&&service.snapshot().busy)return;access.run(()->p2p.connect(device));});b.setEnabled(!busy);}
                if(devices.isEmpty())addText(peers,"尚未发现设备");
            }
            public void onGroup(WifiP2pInfo info,WifiP2pGroup group){
                if(!started)return;
                disconnect.setVisibility(info!=null&&info.groupFormed?View.VISIBLE:View.GONE);
                if(info==null||!info.groupFormed){network.setText("Wi-Fi Direct 未连接");return;}
                if(info.isGroupOwner){network.setText("手机是组主，请在手动 IP 中填写仪表实际地址；不能把手机组主地址当作仪表。");return;}
                if(info.groupOwnerAddress!=null){String value=info.groupOwnerAddress.getHostAddress();if(!HostGuard.isCarHost(value)){network.setText("请核对组主地址 "+value+"，需要时手动填写");return;}if(service==null||!service.snapshot().busy)host.setText(value);network.setText("Wi-Fi Direct 已建组，仪表候选地址："+value+"；请运行网络诊断。");}
            }
        });return true;}catch(RuntimeException e){network.setText("Wi-Fi Direct 不可用："+e.getMessage());return false;}
    }
    private void run(String action,Uri uri){
        if(service==null){message("正在准备，请稍后重试");return;}
        if(service.snapshot().busy){message("请等待当前任务结束");return;}
        String address="";
        if(!DashboardOtaService.IMPORT.equals(action)){
            try{address=address();}catch(IllegalArgumentException e){message(e.getMessage());return;}
            getSharedPreferences("ota29",0).edit().putString("host",address).apply();
        }
        try{DashboardOtaService.command(this,action,address,false,uri,null);}
        catch(RuntimeException e){message("任务启动失败："+e.getMessage());}
    }
    private void confirmPush(){
        if(service==null)return;
        DashboardOtaService.Snapshot s=service.snapshot();
        if(!s.verified){message("请先选择固件并完成预检");return;}
        if(s.busy)return;
        String address;try{address=address();}catch(IllegalArgumentException e){message(e.getMessage());return;}
        final String capturedHost=address;
        new android.app.AlertDialog.Builder(this).setTitle("确认仪表更新")
                .setMessage(address+"\n"+route(s.isZip)+"\n\n"+s.info+
                    "\n\n确认后将发送固件并启动仪表更新。请确认车型匹配、车辆已停车且供电稳定，更新期间请勿断电。")
                .setNegativeButton("取消",null).setPositiveButton("确认更新",(d,w)->{
                    if(service==null||service.snapshot().busy)return;
                    getSharedPreferences("ota29",0).edit().putString("host",capturedHost).apply();
                    try{DashboardOtaService.command(this,DashboardOtaService.PUSH,capturedHost,true,null,s.sha);}
                    catch(RuntimeException e){message("任务启动失败："+e.getMessage());}
                }).show();
    }
    public void clearHistory() {
        if (service==null) { message("正在准备，请稍后重试"); return; }
        if (service.snapshot().busy) { message("任务执行中，暂不能清除历史记录"); return; }
        if (service.clearHistory()) { render(); message("历史记录已清除"); }
        else message("清除失败，请稍后重试");
    }
    private void render(){
        if(logs==null)return;
        DashboardOtaService.Snapshot s=service==null?null:service.snapshot();
        boolean busy=s!=null&&s.busy, ready=s!=null&&!busy, verified=s!=null&&s.verified;
        for(View v:new View[]{pick,recheck,probe,wlan,scan,disconnect,host,clearHistoryButton})v.setEnabled(ready);
        for(int i=0;i<peers.getChildCount();i++)peers.getChildAt(i).setEnabled(ready);
        push.setEnabled(ready&&verified);push.setAlpha(push.isEnabled()?1f:0.45f);
        cancel.setVisibility(busy?View.VISIBLE:View.GONE);
        if(s==null)return;
        show(packageInfo,s.info);show(status,s.status);
        boolean checkMessage=!verified && !s.status.startsWith("上次任务") &&
                (s.status.startsWith("正在") || s.status.startsWith("导入") || s.status.startsWith("任务未完成") || s.status.startsWith("任务已取消"));
        validation.setVisibility(checkMessage?View.VISIBLE:View.GONE);
        if(checkMessage)show(validation,s.status);
        if(!shownSha.equals(s.sha)||s.details.isEmpty()){
            shownSha=s.sha;detail.setVisibility(View.GONE);show(more,"查看校验详情");
        }
        more.setVisibility(s.details.isEmpty()?View.GONE:View.VISIBLE);show(detail,s.details);
        boolean moving=busy&&s.total>0;
        bar.setVisibility(busy?View.VISIBLE:View.GONE);bar.setIndeterminate(!moving);
        progress.setVisibility(busy&&s.sent>0?View.VISIBLE:View.GONE);
        if(moving){
            int units=(int)Math.min(1000,1000L*s.sent/s.total);
            bar.setProgress(units);
            show(progress,(units/10)+"%   "+OtaText.size(s.sent)+" / "+OtaText.size(s.total));
        }else if(busy&&s.sent>0)show(progress,"已读取 "+OtaText.size(s.sent));
        if(logs.getVisibility()==View.VISIBLE)show(logs,s.log);
    }
    @Override protected void onStart(){super.onStart();started=true;bound=bindService(new Intent(this,DashboardOtaService.class),connection,BIND_AUTO_CREATE);main.post(refresh);}
    @Override protected void onResume(){super.onResume();if(access!=null)access.onResume();}
    @Override protected void onStop(){started=false;main.removeCallbacks(refresh);if(bound){unbindService(connection);bound=false;}service=null;super.onStop();}
    @Override protected void onDestroy(){if(access!=null)access.close();if(p2p!=null)p2p.close();main.removeCallbacksAndMessages(null);super.onDestroy();}
}
