package io.github.ghostplane;

import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class GhostTileService extends TileService {
    private final ExecutorService ioPool = Executors.newSingleThreadExecutor();

    @Override
    public void onStartListening() {
        super.onStartListening();
        updateTileAsync();
    }

    @Override
    public void onClick() {
        super.onClick();
        Tile tile = getQsTile();
        if (tile != null) {
            tile.setState(Tile.STATE_UNAVAILABLE);
            tile.setSubtitle("切换中...");
            tile.updateTile();
        }
        ioPool.execute(() -> {
            try {
                HonkServiceClient.Status st = HonkServiceClient.getStatus(false);
                if (st.running) {
                    HonkServiceClient.stop();
                } else {
                    HonkServiceClient.start();
                }
            } catch (Exception ignored) {
            }
            updateTileAsync();
        });
    }

    private void updateTileAsync() {
        ioPool.execute(() -> {
            HonkServiceClient.Status st = HonkServiceClient.getStatus(false);
            String node = "";
            if (st.running) {
                try {
                    ClashApiClient.Snapshot snap = ClashApiClient.fetchSnapshot();
                    node = snap.currentNode;
                } catch (Exception ignored) {
                }
            }
            Tile tile = getQsTile();
            if (tile == null) return;
            tile.setLabel("Kite");
            if (st.running) {
                tile.setState(Tile.STATE_ACTIVE);
                tile.setSubtitle(node.isEmpty() ? "已连接" : node);
            } else {
                tile.setState(Tile.STATE_INACTIVE);
                tile.setSubtitle("未连接");
            }
            tile.updateTile();
        });
    }
}
