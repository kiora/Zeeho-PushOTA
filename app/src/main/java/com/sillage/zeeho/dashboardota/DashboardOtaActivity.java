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
    private VehicleModel pendingModel=VehicleModel.NONE;
    private VehicleModel model=VehicleModel.NONE;
    private VehicleModel pickerModel=VehicleModel.NONE;
    private MaterialButton modelPicker;
    private TextView modelHint;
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
        if(code==PICK && pickerModel==model && model!=VehicleModel.NONE){
            if(service==null){pendingImport=uri;pendingModel=model;}
            else run(DashboardOtaService.IMPORT,uri);
        }
    }
    private void choose(){
        pickerModel=model;
        Intent i=new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
        try{startActivityForResult(i,PICK);}
        catch(ActivityNotFoundException ex){message("未找到文件管理器");}
    }
    private final ServiceConnection connection=new ServiceConnection(){
        public void onServiceConnected(ComponentName name,IBinder binder){service=((DashboardOtaService.LocalBinder)binder).service();render();if(pendingImport!=null){Uri uri=pendingImport;pendingImport=null;if(pendingModel==model)run(DashboardOtaService.IMPORT,uri);pendingModel=VehicleModel.NONE;}}
        public void onServiceDisconnected(ComponentName name){service=null;}
    };
    @Override protected void onCreate(Bundle state){
        super.onCreate(state);
        inline=getResources().getConfiguration().screenWidthDp>=350 &&
                getResources().getConfiguration().fontScale<=1.2f;
        header("仪表更新","选择固件并校验，确认后再发送");
        model=state==null?VehicleModel.NONE:VehicleModel.from(state.getString("model"));
        pickerModel=state==null?VehicleModel.NONE:VehicleModel.from(state.getString("pickerModel"));
        LinearLayout box=card("车型",null);
        modelPicker=addButton(box,model.label,this::chooseModel);
        modelPicker.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        modelPicker.setContentDescription("车型："+model.label);
        modelPicker.setCompoundDrawablesRelativeWithIntrinsicBounds(0,0,android.R.drawable.arrow_down_float,0);
        modelHint=addText(box,"");
        box=card("固件",null);
        LinearLayout row=pair(box);
        pick=addButton(row,"选择文件",()->choose());
        recheck=addButton(row,"重新校验",()->run(DashboardOtaService.IMPORT,null));
        packageInfo=addText(box,"");
        packageInfo.setVisibility(View.GONE);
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
        host=new EditText(this);host.setSingleLine(true);host.setGravity(Gravity.CENTER);host.setTextColor(colors.ink);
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
    private void chooseModel(){
        if(service!=null && service.snapshot().busy)return;
        PopupMenu popup=new PopupMenu(this,modelPicker);
        popup.getMenu().add(0,1,0,VehicleModel.AE5I.label);
        popup.getMenu().add(0,2,1,VehicleModel.AE4_MAX_MY25.label);
        popup.getMenu().add(0,3,2,VehicleModel.AE7_FB70.label);
        popup.setOnMenuItemClickListener(item->{
            if(service!=null && service.snapshot().busy)return false;
            VehicleModel next=switch(item.getItemId()) {
                case 1 -> VehicleModel.AE5I;
                case 2 -> VehicleModel.AE4_MAX_MY25;
                case 3 -> VehicleModel.AE7_FB70;
                default -> VehicleModel.NONE;
            };
            if(next==VehicleModel.NONE)return false;
            if (model!=next && service!=null) service.invalidateModelApproval();
            model=next;
            modelPicker.setText(model.label);
            modelPicker.setContentDescription("车型："+model.label);
            render();
            return true;
        });
        popup.show();
    }
    @Override protected void onSaveInstanceState(Bundle out){
        out.putString("model",model.name());out.putString("pickerModel",pickerModel.name());
        super.onSaveInstanceState(out);
    }
    private void run(String action,Uri uri){
        if(model==VehicleModel.NONE){message("请先选择车型");return;}
        if(service==null){message("正在准备，请稍后重试");return;}
        if(service.snapshot().busy){message("请等待当前任务结束");return;}
        String address="";
        if(!DashboardOtaService.IMPORT.equals(action)){
            try{address=address();}catch(IllegalArgumentException e){message(e.getMessage());return;}
            getSharedPreferences("ota29",0).edit().putString("host",address).apply();
        }
        try{DashboardOtaService.command(this,action,address,false,uri,null,model);}
        catch(RuntimeException e){message("任务启动失败："+e.getMessage());}
    }
    private void confirmPush(){
        if(service==null)return;
        DashboardOtaService.Snapshot s=service.snapshot();
        if(!s.verified || s.checkedModel!=model){message("请先选择固件并完成校验");return;}
        VehicleModel capturedModel=model;
        if(s.busy)return;
        String address;try{address=address();}catch(IllegalArgumentException e){message(e.getMessage());return;}
        final String capturedHost=address;
        final boolean ae7=capturedModel==VehicleModel.AE7_FB70;
        final boolean confirmRaw=ae7 || capturedModel==VehicleModel.AE4_MAX_MY25;
        android.widget.CheckBox targetCheck=new android.widget.CheckBox(this);
        targetCheck.setText("已核对 "+(ae7?"FB70":"FE41")+" 铭牌，且直连该仪表的维护网络");
        targetCheck.setTextColor(colors.ink);
        android.widget.CheckBox sendOnly=new android.widget.CheckBox(this);
        sendOnly.setText("仅发送固件，不启动更新");
        sendOnly.setTextColor(colors.ink);
        LinearLayout inset=column();
        inset.setPadding(dp(20),0,dp(20),0);
        if(confirmRaw) inset.addView(targetCheck);
        inset.addView(sendOnly);
        android.app.AlertDialog.Builder dialog=new android.app.AlertDialog.Builder(this).setTitle("确认仪表更新")
                .setMessage(address+"\n"+capturedModel.label+"\n"+
                    (capturedModel==VehicleModel.AE4_MAX_MY25?"仅使用 10086": "优先 10950，连接不上时改用 10086")+
                    "\n\n"+s.info+(ae7?"\n\n请停车并保持供电，更新期间请勿断电。":
                    "\n\n确认后将发送固件并启动仪表更新。请确认车型匹配、车辆已停车且供电稳定，更新期间请勿断电。"));
        dialog.setView(inset);
        android.app.AlertDialog shown=dialog.setNegativeButton("取消",null).setPositiveButton("确认更新",(d,w)->{
                    if(confirmRaw && !targetCheck.isChecked())return;
                    if(service==null||service.snapshot().busy||model!=capturedModel)return;
                    if(confirmRaw){
                        try{if(!capturedHost.equals(address())){message("仪表地址已变化，请重新确认");return;}}
                        catch(IllegalArgumentException e){message(e.getMessage());return;}
                    }
                    getSharedPreferences("ota29",0).edit().putString("host",capturedHost).apply();
                    try{DashboardOtaService.command(this,DashboardOtaService.PUSH,capturedHost,!sendOnly.isChecked(),null,s.sha,capturedModel,confirmRaw && targetCheck.isChecked());}
                    catch(RuntimeException e){message("任务启动失败："+e.getMessage());}
                }).show();
        if(confirmRaw){
            shown.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setEnabled(false);
            targetCheck.setOnCheckedChangeListener((box,checked)->
                    shown.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setEnabled(checked));
        }
    }
    public void clearHistory() {
        if (service==null) { message("正在准备，请稍后重试"); return; }
        if (service.snapshot().busy) { message("任务执行中，暂不能清除历史记录"); return; }
        service.clearHistory(cleared -> {
            if (cleared) { render(); message("历史记录已清除"); }
            else message("清除失败，请稍后重试");
        });
    }
    private void render(){
        if(logs==null)return;
        DashboardOtaService.Snapshot s=service==null?null:service.snapshot();
        boolean busy=s!=null&&s.busy, ready=s!=null&&!busy&&model!=VehicleModel.NONE;
        boolean verified=s!=null&&s.verified&&s.checkedModel==model;
        modelPicker.setEnabled(!busy);
        boolean fe41=model==VehicleModel.AE4_MAX_MY25;
        show(modelHint,model==VehicleModel.NONE?"请先选择车型":fe41
                ?"驻车、非 READY 时，先按住右摇杆中键，再按下左摇杆中键，等仪表显示 OTA Update... 后连接车辆WIFI进行更新"
                :model==VehicleModel.AE7_FB70
                ?"1. 驻车、非 READY 时，连接车辆WIFI后直接进行更新 或 2. 驻车、非 READY 时，先按住右摇杆中键，再按下左摇杆中键，等仪表显示 OTA Update... 后连接车辆WIFI进行更新"
                :"1. 驻车、非 READY 时，连接车辆WIFI后直接进行更新 或 2. 先按住下，再按住SET，保持不松重启车机直至仪表显示 OTA Update... 后连接车辆WIFI进行更新");
        for(View v:new View[]{pick,recheck,probe,wlan,scan,disconnect,host,clearHistoryButton})v.setEnabled(ready);
        for(int i=0;i<peers.getChildCount();i++)peers.getChildAt(i).setEnabled(ready);
        push.setEnabled(ready&&verified);push.setAlpha(push.isEnabled()?1f:0.45f);
        cancel.setVisibility(busy?View.VISIBLE:View.GONE);
        if(s==null)return;
        boolean showPackage=verified||busy||(model!=VehicleModel.NONE && s.info.contains("\n"));
        packageInfo.setVisibility(showPackage?View.VISIBLE:View.GONE);
        if(showPackage)show(packageInfo,s.info);
        show(status,model==VehicleModel.NONE&&!busy?"等待选择车型":s.status);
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
