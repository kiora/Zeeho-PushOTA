package com.sillage.zeeho;
import android.content.*;import android.graphics.Color;
public final class Palette {
 public final int background,card,ink,muted,primary,onPrimary,tint;
 public Palette(Context c){android.content.SharedPreferences p=c.getSharedPreferences("ui",0);boolean dark=p.getBoolean("darkUI",false);int color=0xff7449d6;try{color=Color.parseColor(p.getString("accent3","#7449D6"));}catch(Exception ignored){}primary=color;onPrimary=(Color.red(color)*299+Color.green(color)*587+Color.blue(color)*114)>165000?0xff171525:0xffffffff;background=dark?0xff16131d:0xfff3eff8;card=dark?0xff211c2b:0xffffffff;ink=dark?0xfff4f0fa:0xff171525;muted=dark?0xffb0a7c0:0xff827b96;tint=blend(color,card,dark?.25f:.11f);}
 static int blend(int a,int b,float t){return Color.rgb((int)(Color.red(a)*t+Color.red(b)*(1-t)),(int)(Color.green(a)*t+Color.green(b)*(1-t)),(int)(Color.blue(a)*t+Color.blue(b)*(1-t)));}
}
