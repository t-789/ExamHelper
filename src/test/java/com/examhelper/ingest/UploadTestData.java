package com.examhelper.ingest;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.apache.poi.xwpf.usermodel.XWPFDocument;

/** 上传测试共用的资料构造器（不启动 Spring 上下文，恢复测试也可复用）。 */
final class UploadTestData {

    static final int MIB = 1024 * 1024;

    private UploadTestData() {
    }

    static byte[] randomBytes(int size, long seed) {
        byte[] data = new byte[size];
        new Random(seed).nextBytes(data);
        return data;
    }

    static byte[] zeroBytes(int size) {
        return new byte[size];
    }

    static byte[] zip(Map<String, byte[]> entries) throws IOException {
        try (ByteArrayOutputStream out = new ByteArrayOutputStream();
             ZipOutputStream zip = new ZipOutputStream(out)) {
            for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue());
                zip.closeEntry();
            }
            return out.toByteArray();
        }
    }

    static byte[] docx(String... paragraphs) throws IOException {
        try (XWPFDocument doc = new XWPFDocument();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            for (String paragraph : paragraphs) {
                doc.createParagraph().createRun().setText(paragraph);
            }
            doc.write(out);
            return out.toByteArray();
        }
    }

    /** 单个 docx 的合法小 zip，用于分片/合并/幂等场景。 */
    static byte[] smallValidZip() throws IOException {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("课件/第一章.docx",
                docx("第一章 随机事件与概率", "定义：概率是随机事件发生可能性的度量。"));
        return zip(entries);
    }

    /** 覆盖 OK / SKIPPED / LOW_TEXT / ERROR 的多文件 zip，并含 >1MiB 填充以形成多分片。 */
    static byte[] mixedZip() throws IOException {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("课件/第一章.docx",
                docx("第一章 随机事件与概率", "定理：互斥事件满足 P(A∪B)=P(A)+P(B)。"));
        entries.put("课件/源码.java", "public class Demo {}".getBytes(StandardCharsets.UTF_8));
        entries.put("课件/扫描页.docx", docx());
        entries.put("课件/损坏.docx", new byte[]{9, 8, 7, 6, 5, 4, 3, 2, 1});
        entries.put("说明.bin", randomBytes(1_100_000, 42));
        return zip(entries);
    }

    static byte[] manyDocxZip(int count) throws IOException {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        for (int i = 0; i < count; i++) {
            entries.put("批量/第" + i + "章.docx",
                    docx("第 " + i + " 章", "这是用于延长导入时间的测试段落，内容长度足够。"));
        }
        return zip(entries);
    }

    static String sha256(byte[] data) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            return java.util.HexFormat.of().formatHex(md.digest(data));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}