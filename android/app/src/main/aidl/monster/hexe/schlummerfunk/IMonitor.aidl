package monster.hexe.schlummerfunk;

import android.view.Surface;
import monster.hexe.schlummerfunk.IMonitorListener;

/** The user interface and the monitoring service run in different processes. Payloads are JSON. */
interface IMonitor {
    void register(IMonitorListener listener);
    void unregister(IMonitorListener listener);
    void command(String json);
    String readLog();
    /** Null detaches; returns when the old surface is no longer used. */
    void setVideoSurface(String pairId, in Surface surface);
}
