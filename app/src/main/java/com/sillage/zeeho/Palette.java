package com.sillage.zeeho;
import android.content.*;import android.graphics.Color;
public final class Palette {
 public final int background,card,ink,muted,primary,onPrimary,tint;
 public Palette(Context c){int color=0xff7449d6;primary=color;onPrimary=0xffffffff;background=0xfff3eff8;card=0xffffffff;ink=0xff171525;muted=0xff827b96;tint=blend(color,card,.11f);}
 static int blend(int a,int b,float t){return Color.rgb((int)(Color.red(a)*t+Color.red(b)*(1-t)),(int)(Color.green(a)*t+Color.green(b)*(1-t)),(int)(Color.blue(a)*t+Color.blue(b)*(1-t)));}
}
