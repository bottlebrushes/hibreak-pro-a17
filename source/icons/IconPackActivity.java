package local.bigme.bwicons;

import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/** A launcher entry, not a settings writer: users select their pack in their own launcher. */
public final class IconPackActivity extends Activity {
    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        int unit = Math.round(16 * getResources().getDisplayMetrics().density);
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setGravity(Gravity.CENTER);
        page.setPadding(unit, unit, unit, unit);
        page.setBackgroundColor(Color.WHITE);
        ImageView logo = new ImageView(this);
        logo.setImageDrawable(getApplicationInfo().loadIcon(getPackageManager()));
        page.addView(logo, 6 * unit, 6 * unit);
        TextView title = new TextView(this);
        title.setText(getApplicationInfo().loadLabel(getPackageManager()));
        title.setTextColor(Color.BLACK);
        title.setTextSize(22);
        title.setPadding(0, unit, 0, unit);
        page.addView(title);
        TextView message = new TextView(this);
        message.setText("Choose this pack in your launcher’s icon settings. New apps use the same outlined tiles in launchers that support icon masking.");
        message.setTextSize(16);
        message.setTextColor(Color.BLACK);
        message.setGravity(Gravity.CENTER);
        page.addView(message);
        setContentView(page);
    }
}
