package com.android.internal.telephony.metrics;
// The legacy IMS app writes diagnostic counters through this removed API.
// No interaction with the modem, SIM, Android settings or registration state.
public final class TelephonyMetrics {
    private static final TelephonyMetrics INSTANCE = new TelephonyMetrics();
    public static TelephonyMetrics getInstance() { return INSTANCE; }
    public void writeOnRilSolicitedResponse(int phone, int serial, int error, int request, Object response) {}
    public void writeOnRilTimeoutResponse(int phone, int serial, int request) {}
    public void writeRilAnswer(int phone, int serial) {}
    public void writeRilSendSms(int phone, int serial, int tech, int format, long messageId) {}
}
