package com.sillage.zeeho;

import android.graphics.Typeface;
import android.view.Gravity;
import android.view.View;
import android.widget.*;
import androidx.appcompat.app.AppCompatActivity;

public final class AssistantPageHeader {
    private AssistantPageHeader() {}
    private static int dp(AppCompatActivity a,int n){return Math.round(n*a.getResources().getDisplayMetrics().density);}
    private static TextView label(AppCompatActivity a,String text,int size,int color,boolean bold){
        TextView v=new TextView(a);v.setText(text);v.setTextSize(size);v.setTextColor(color);
        v.setFontFeatureSettings("kern");v.setLineSpacing(dp(a,2),1.1f);
        if(bold)v.setTypeface(Typeface.create("sans-serif-medium",Typeface.NORMAL));return v;
    }
    public static LinearLayout create(AppCompatActivity a,Palette colors,String title,String subtitle){
        LinearLayout header=new LinearLayout(a);header.setOrientation(LinearLayout.VERTICAL);
        TextView titleView=label(a,title,23,colors.ink,true);
        titleView.setGravity(Gravity.CENTER_VERTICAL);
        titleView.setMinHeight(dp(a,44));
        header.addView(titleView,new LinearLayout.LayoutParams(-1,-2));
        header.addView(new View(a),new LinearLayout.LayoutParams(1,dp(a,12)));
        TextView copy=label(a,subtitle,13,colors.muted,false);
        LinearLayout.LayoutParams copyParams=new LinearLayout.LayoutParams(-1,-2);copyParams.bottomMargin=dp(a,14);header.addView(copy,copyParams);
        header.addView(new View(a),new LinearLayout.LayoutParams(1,dp(a,4)));
        return header;
    }
}
