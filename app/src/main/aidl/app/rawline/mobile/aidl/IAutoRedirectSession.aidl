package app.rawline.mobile.aidl;

interface IAutoRedirectSession {
    void close() = 1;
    void updateRouteAddressSet() = 2;
}
