package cn.xianhua.pocketkit.mtkit;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * MT 工具套件与外部管理器完全解耦的统一数据源契约。
 * 无论是本地文件、SAF 文档 URI、ZIP/APK 内虚拟条目还是纯内存字节数组，均通过此接口无感接入。
 */
public interface MtSource {
    /** 条目短名称（如 "AndroidManifest.xml"、"config.json"） */
    String name();

    /** 用于界面顶部展示的完整路径或位置描述 */
    String displayPath();

    /** 已知字节长度；若未知返回 -1L */
    long size();

    /** 是否支持原位保存覆写 */
    boolean writable();

    /** 打开新的只读输入流（调用方负责关闭，支持多次独立读取） */
    InputStream openRead() throws Exception;

    /** 打开原位覆写输出流；不支持写入时抛出 IOException */
    default OutputStream openWrite() throws Exception {
        throw new IOException("当前来源为只读模式，请使用导出或另存为");
    }

    /**
     * 若底层对应本机真实可读 File（如本地文件或已缓存压缩包），返回该 File 以启用
     * RandomAccessFile 或 ZipFile 随机访问快路径；否则返回 null。
     */
    default File asLocalFile() {
        return null;
    }

    /** 是否支持在原文件同目录写入 .bak 备份副本 */
    default boolean supportsBackup() {
        return false;
    }

    /** 将修改前的原始字节写入同目录 .bak 备份文件 */
    default void writeBackup(byte[] originalBytes) throws Exception {
        throw new IOException("当前来源不支持在同目录创建 .bak 备份");
    }
}
