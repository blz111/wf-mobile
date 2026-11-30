package dev.wfassistant.mobile;

import android.content.Context;
import android.content.SharedPreferences;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

final class Screen {
    static boolean dark(Context context) {
        return appearance(context).getBoolean("dark", false);
    }

    static void setDark(Context context, boolean dark) {
        appearance(context).edit().putBoolean("dark", dark).apply();
    }

    private static SharedPreferences appearance(Context context) {
        return context.getSharedPreferences("appearance", Context.MODE_PRIVATE);
    }

    static String version(Context context) {
        try {
            return context.getPackageManager().getPackageInfo(context.getPackageName(), 0).versionName;
        } catch (android.content.pm.PackageManager.NameNotFoundException error) {
            return "未知";
        }
    }

    static TextView text(LinearLayout parent, String text) {
        Context context = parent.getContext();
        TextView label = new TextView(context);
        label.setText(text);
        label.setTextSize(15);
        label.setTextColor(new DashboardPalette(dark(context)).getInk());
        int padding = dp(context, 6);
        label.setPadding(0, padding, 0, padding);
        parent.addView(label);
        return label;
    }

    static Button button(LinearLayout parent, String text, Runnable action) {
        Button button = new Button(parent.getContext());
        button.setText(text);
        button.setOnClickListener(view -> action.run());
        parent.addView(button);
        return button;
    }

    static int dp(Context context, int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }
}
