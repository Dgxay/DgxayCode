package com.dgxay.code;

/**
 * 运行在 Shizuku UserService（shell / ADB 权限进程）中的文件与命令接口。
 */
interface IDcbShell {
    String ping();

    String execJson(String script, String cwd, int timeoutMs);

    String startStream(String requestId, String script, String cwd);

    String pollStream(String requestId, int waitMs);

    void abortStream(String requestId);

    String stat(String path);

    /** 分页列出目录：返回 {entries:[{name,dir,size}], total, nextOffset, hasMore, error?} */
    String listDirPage(String path, int offset, int limit);

    byte[] readFileChunk(String path, long offset, int len);

    void writeFileRange(String path, long offset, in byte[] data, boolean truncateBefore, boolean truncateAfter);

    void mkdirs(String path);

    void delete(String path);

    void destroy();
}
