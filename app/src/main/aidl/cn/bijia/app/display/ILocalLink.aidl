package cn.bijia.app.display;

// Private to this APK. Neither a network destination nor an executable is an argument.
interface ILocalLink {
    int pair(String code);
    int connect(boolean legacyIdentity);
    boolean live(int displayId, String shopPackage);
    int open(String shopPackage);
    boolean goBack(int displayId, String shopPackage);
    void closeVisit();
}
