package local.eink.shade;

import android.app.PendingIntent;
import android.content.Intent;
import android.provider.Settings;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/** Native Android Quick Settings tile for HiBreak Pro dual Cool + Warm front light controls. */
public final class FrontlightTileService extends TileService {
    private static int rawToPct(int raw) {
        return (int) Math.round(Math.sqrt(Math.max(0, raw) / 254.0) * 100);
    }

    private int level(String ch) {
        return Settings.Global.getInt(getContentResolver(), "eink_light_" + ch, 0);
    }

    @Override public void onStartListening() {
        Tile tile = getQsTile();
        if (tile == null) return;
        int cold = rawToPct(level("cold"));
        int warm = rawToPct(level("warm"));
        boolean on = cold + warm > 0;
        tile.setLabel("Front light");
        tile.setSubtitle(on ? ("Cool " + cold + "% \u00B7 Warm " + warm + "%") : "Off");
        tile.setState(on ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        tile.updateTile();
    }

    @Override public void onClick() {
        Intent i = new Intent(this, FrontlightActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION);
        PendingIntent pi = PendingIntent.getActivity(
                this, 0, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        startActivityAndCollapse(pi);
    }
}
