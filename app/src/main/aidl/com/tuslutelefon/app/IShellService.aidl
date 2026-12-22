package com.tuslutelefon.app;

import android.view.Surface;

interface IShellService {
    void destroy() = 16777114;
    int createDisplay(in Surface surface, int width, int height, int densityDpi) = 1;
    void resizeDisplay(int width, int height, int densityDpi) = 2;
    void releaseDisplay() = 3;
    void launchAppOnDisplay(String packageName, String className) = 4;
    void sendKey(int keyCode) = 5;
    void sendTap(float x, float y) = 6;
    void sendSwipe(float x1, float y1, float x2, float y2, int durationMs) = 7;
    String getLastError() = 8;
    void sendTouch(int action, float x, float y, long downTime) = 9;
}
