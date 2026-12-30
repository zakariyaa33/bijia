package cn.bijia.app.offline;

// App-private. The worker selects a verified catalog entry and never accepts file paths.
interface IVision {
    int load(String modelId);
    String recognize(String prompt, in byte[] jpeg);
}
