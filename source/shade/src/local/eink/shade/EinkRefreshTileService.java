package local.eink.shade;

import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/** Native Android Quick Settings tile that triggers a full e-ink screen refresh (EINK_FORCE_CLEAR). */
public final class EinkRefreshTileService extends TileService {
    private final Handler main = new Handler(Looper.getMainLooper());

    @Override public void onStartListening() {
        Tile tile = getQsTile();
        if (tile == null) return;
        tile.setLabel("E-ink refresh");
        tile.setState(Tile.STATE_INACTIVE);
        tile.updateTile();
    }

    @Override public void onClick() {
        main.postDelayed(() -> sendBroadcast(new Intent("EINK_FORCE_CLEAR")), 120);
    }
}
