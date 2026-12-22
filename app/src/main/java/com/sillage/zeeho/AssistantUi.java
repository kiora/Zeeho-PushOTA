package com.sillage.zeeho;

import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.widget.*;
import com.google.android.material.button.MaterialButton;

public abstract class AssistantUi extends AssistantToolActivity {
    private LinearLayout page;
    protected Palette colors;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        colors = new Palette(this);
        LinearLayout frame = column(); frame.setBackgroundColor(colors.background);
        ScrollView scroll = new ScrollView(this); scroll.setFillViewport(true); scroll.setClipToPadding(false);
        page = column(); page.setPadding(dp(18),dp(18),dp(18),dp(30));
        scroll.addView(page,new ScrollView.LayoutParams(-1,-2));
        frame.addView(scroll,new LinearLayout.LayoutParams(-1,0,1)); setContentView(frame);
    }
    protected int dp(int n){return Math.round(n*getResources().getDisplayMetrics().density);}
    protected LinearLayout column(){LinearLayout l=new LinearLayout(this);l.setOrientation(LinearLayout.VERTICAL);return l;}
    protected GradientDrawable surface(int color,int radius){GradientDrawable d=new GradientDrawable();d.setColor(color);d.setCornerRadius(dp(radius));return d;}
    protected TextView label(String value,int size,int color,boolean bold){
        TextView t=new TextView(this);t.setText(value);t.setTextSize(size);t.setTextColor(color);
        t.setFontFeatureSettings("kern");t.setLineSpacing(dp(2),1.1f);
        if(bold)t.setTypeface(Typeface.create("sans-serif-medium",Typeface.NORMAL));return t;
    }

    protected void header(String title,String subtitle){
        page.addView(AssistantPageHeader.create(this,colors,title,subtitle),new LinearLayout.LayoutParams(-1,-2));
    }
    protected LinearLayout card(String title,String subtitle){
        LinearLayout c=column();c.setPadding(dp(18),dp(18),dp(18),dp(18));c.setBackground(surface(colors.card,20));
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-1,-2);lp.bottomMargin=dp(14);page.addView(c,lp);
        if(title!=null){TextView t=label(title,17,colors.ink,true);c.addView(t);}
        if(subtitle!=null){TextView t=label(subtitle,12,colors.muted,false);t.setPadding(0,dp(7),0,dp(12));c.addView(t);}return c;
    }
    protected MaterialButton button(String title,Runnable action){MaterialButton b=new MaterialButton(this);b.setText(title);b.setAllCaps(false);b.setCornerRadius(dp(14));b.setMinHeight(dp(52));b.setOnClickListener(v->action.run());return b;}

    protected void message(String t){Toast.makeText(this,t,Toast.LENGTH_LONG).show();}
}
