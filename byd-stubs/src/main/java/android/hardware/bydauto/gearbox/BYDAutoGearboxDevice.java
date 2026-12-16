package android.hardware.bydauto.gearbox;

import android.content.Context;

/**
 * Stub. Gear values from getGearboxAutoModeType(): 1=P 2=R 3=N 4=D 5=M 6=S.
 * Do not register the gearbox listener from a shell-UID process: BYD's framework
 * crashes its own handler thread there (UID check inside learningEPB).
 */
public class BYDAutoGearboxDevice {
    public static BYDAutoGearboxDevice getInstance(Context context) { throw new RuntimeException("stub"); }
    public int getGearboxAutoModeType() { throw new RuntimeException("stub"); }
}
