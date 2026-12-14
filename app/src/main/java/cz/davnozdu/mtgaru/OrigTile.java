package cz.davnozdu.mtgaru;

import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/**
 * Плитка в шторке: «MTGA: оригинал». Включена — в игре английский текст, выключена — русский.
 * Агент в игре раз в 1.5 с спрашивает состояние у локального сервера лаунчера, поэтому, пока
 * показан оригинал, процесс лаунчера держит foreground-служба.
 */
public class OrigTile extends TileService {

    @Override
    public void onStartListening() {
        refresh();
    }

    @Override
    public void onClick() {
        if (!GameOpts.original(this)) {
            refresh();
            return;
        }
        boolean on = !GameOpts.showOriginal(this);
        GameOpts.setShowOriginal(this, on);
        RuServer.obtain(this);                 // сервер должен отвечать агенту
        if (on) Fgs.start(this);
        else Fgs.stopIfIdle(this);
        refresh();
    }

    private void refresh() {
        Tile t = getQsTile();
        if (t == null) return;
        if (!GameOpts.original(this)) {
            t.setState(Tile.STATE_UNAVAILABLE);
        } else {
            t.setState(GameOpts.showOriginal(this) ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        }
        t.updateTile();
    }
}
