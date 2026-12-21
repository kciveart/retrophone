package com.tuslutelefon.app;

import android.view.Surface;

interface IShellService {
    int createDisplay(in Surface surface, int width, int height, int densityDpi);
    void resizeDisplay(int width, int height, int densityDpi);
    void releaseDisplay();
    void launchAppOnDisplay(String packageName, String className);
    void sendKey(int keyCode);
    void sendTap(float x, float y);
    void sendSwipe(float x1, float y1, float x2, float y2, int durationMs);
    String getLastError();
    void destroy() = 16777114;
}
