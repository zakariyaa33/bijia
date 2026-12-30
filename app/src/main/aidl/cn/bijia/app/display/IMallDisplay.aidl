package cn.bijia.app.display;

// No model output, URLs, arbitrary intents or commands cross this boundary.
interface IMallDisplay {
    int open(String shopPackage) = 1;
    boolean goBack(int displayId, String shopPackage) = 2;
    void close() = 3;
    void destroy() = 16777114;
}
