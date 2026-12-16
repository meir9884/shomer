package android.hardware.bydauto.bodywork;

import android.hardware.IBYDAutoListener;

/** Stub. Power level: 0 off, 1 accessory, 2+ on; 4 and 255 are invalid readings. */
public class AbsBYDAutoBodyworkListener implements IBYDAutoListener {
    public void onPowerLevelChanged(int level) {}
}
