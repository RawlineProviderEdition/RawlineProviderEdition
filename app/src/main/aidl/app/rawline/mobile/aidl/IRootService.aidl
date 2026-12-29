package app.rawline.mobile.aidl;

import app.rawline.mobile.aidl.IAutoRedirectHandler;
import app.rawline.mobile.aidl.IAutoRedirectSession;

interface IRootService {
    void destroy() = 16777114;
    String probe() = 1;
    ParcelFileDescriptor openTun(String optionsJson, IBinder clientToken) = 2;
    void updateTun(String optionsJson) = 3;
    void stopTun(boolean keepBlock) = 4;
    void cleanup() = 5;
    void setPortLock(String optionsJson) = 6;
    int findConnectionOwner(int ipProtocol, String sourceAddress, int sourcePort, String destinationAddress, int destinationPort) = 7;
    String listUsers() = 8;
    String tetherInterfaces() = 9;
    boolean isTetherOffloadDisabled() = 10;
    void setTetherOffloadDisabled(boolean disabled) = 11;
    String dumpState() = 12;
    IAutoRedirectSession startAutoRedirect(in byte[] options, IAutoRedirectHandler handler) = 13;
    void controlTransparentSocket(in ParcelFileDescriptor fd, String bindAddress, int bindPort) = 14;
}
