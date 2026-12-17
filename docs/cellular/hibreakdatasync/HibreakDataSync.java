import java.lang.reflect.*;
import java.util.*;

public class HibreakDataSync {
    public static void main(String[] args) throws Exception {
        Class<?> c = Class.forName("vendor.mediatek.hardware.mtkradioex.V3_0.IMtkRadioEx");
        Method getSvc = c.getMethod("getService", String.class, boolean.class);
        Method sync = c.getMethod("syncDataSettingsToMd", int.class, ArrayList.class);
        Object svc = getSvc.invoke(null, "mtkAssist1", false);
        if (svc == null) {
            System.err.println("mtkAssist1 unavailable");
            System.exit(2);
        }
        if (args.length == 1 && "check".equals(args[0])) {
            System.out.println("assist-ready");
            return;
        }
        if (args.length != 2) {
            System.err.println("usage: HibreakDataSync <check | <data 0|1> <roaming 0|1>>");
            System.exit(1);
        }
        int data = Integer.parseInt(args[0]);
        int roaming = Integer.parseInt(args[1]);
        if ((data != 0 && data != 1) || (roaming != 0 && roaming != 1)) {
            throw new IllegalArgumentException("data and roaming must be 0 or 1");
        }
        // Matches stock Bigme MtkTelephonyAssist.apk DataStateController.syncDataSettingToMd:
        // [dataEnabled, roamingEnabled, -2, -2, -2] -> AT+ECNCFG=<data>,<roaming>,,0 (no slot change).
        ArrayList<Integer> flags = new ArrayList<Integer>(Arrays.asList(data, roaming, -2, -2, -2));
        int serial = 74000 + (int) (System.currentTimeMillis() % 10000);
        sync.invoke(svc, serial, flags);
        System.out.println("synced serial=" + serial + " data=" + data + " roaming=" + roaming);
    }
}
