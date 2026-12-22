package com.sillage.zeeho;
import android.os.Bundle;
import androidx.appcompat.app.AppCompatActivity;
import com.sillage.zeeho.push.R;
public class AssistantToolActivity extends AppCompatActivity {
    @Override protected void onCreate(Bundle state) {
        setTheme(getSharedPreferences("ui",0).getBoolean("darkUI",false)
            ? R.style.AssistantDark : R.style.AssistantLight);
        super.onCreate(state);
    }
}