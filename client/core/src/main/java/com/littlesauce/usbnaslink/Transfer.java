package com.littlesauce.usbnaslink;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Map;

/**
 * 断点续传：下载走 HTTP Range，上传走「简单 POST」分块。
 * 三端（桌面 / 安卓 / 网页）共用，core 层不依赖 Android 或 Swing。
 *
 * <p>服务端契约见 HttpServer.handleUploadChunk / handlePut / sendFile：
 * <ul>
 *   <li>查询偏移：GET /_upload/status?f=&size= → uploaded / complete / canResume</li>
 *   <li>上传分块：POST /_upload/chunk?f=&start=&size= + body 裸字节（无任何自定义头，
 *       避免手机 WebView 对带 Content-Range 的 PUT 直接 onerror）。服务端合成
 *       Content-Range 后复用 handlePut：200 回 Range: bytes=0-(have-1) 继续，
 *       409 表示偏移不匹配，201 完成</li>
 *   <li>下载分块：GET + Range: bytes=N- → 206 追加；200 表示服务端不接受 Range，从头覆盖</li>
 * </ul>
 */
public final class Transfer {
    private Transfer() { }

    /** 单次上传块大小（4MB），一块失败只重发这一块 */
    public static final long UPLOAD_CHUNK = 4L * 1024 * 1024;
    private static final int CONNECT_TIMEOUT = 4000;

    public interface Step {
        void onStep(long done, long total);
    }

    private static String lastError = "";
    public static String lastError() { return lastError; }

    /** 查询服务端已收到的字节数 */
    public static final class Status {
        public boolean ok, complete, canResume;
        public String file;
        public long size, uploaded;
    }

    /**
     * GET /_upload/status。失败返回 null，原因在 {@link #lastError()}。
     */
    public static Status status(String baseUrl, String cookie, String remotePath,
                                long size, int timeoutMs) {
        lastError = "";
        String url = trim(baseUrl) + "/_upload/status?f=" + Session.pct(remotePath)
                + "&size=" + size;
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setRequestMethod("GET");
            c.setConnectTimeout(CONNECT_TIMEOUT);
            c.setReadTimeout(timeoutMs);
            c.setRequestProperty("User-Agent", "USBNASLink/1.0");
            if (has(cookie)) c.setRequestProperty("Cookie", Session.cookieHeader(cookie));
            String body = Music.readAllPublic(c.getInputStream(), 64 * 1024);
            Map<String, Object> m = Music.Json.parseObject(body);
            if (m == null) { lastError = "status 返回非 JSON"; return null; }
            Status s = new Status();
            s.ok = isTrue(m.get("ok"));
            s.file = str(m.get("file"));
            s.size = num(m.get("size"));
            s.uploaded = num(m.get("uploaded"));
            s.complete = isTrue(m.get("complete"));
            s.canResume = isTrue(m.get("canResume"));
            if (!s.ok) lastError = str(m.get("error"));
            return s;
        } catch (Throwable t) {
            lastError = describe(t);
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /**
     * 断点下载到 {@code local}。文件已存在时当作 .part 从尾部续。
     * 服务端接受 Range（206）就追加，否则 200 从头覆盖。网络中断直接返回 false，
     * 下次再调会从 local 的新长度继续。
     */
    public static boolean download(String baseUrl, String cookie, String remotePath,
                                   File local, Step onStep, int timeoutMs) {
        lastError = "";
        String url = trim(baseUrl) + "/" + Music.encodePathPublic(remotePath);
        File parent = local.getParentFile();
        if (parent != null && !parent.exists()) {
            //noinspection ResultOfMethodCallIgnored
            parent.mkdirs();
        }
        long have = local.isFile() ? local.length() : 0;
        long total = -1;
        int rounds = 0;
        while (rounds++ < 4096) {
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(url).openConnection();
                c.setRequestMethod("GET");
                c.setConnectTimeout(CONNECT_TIMEOUT);
                c.setReadTimeout(timeoutMs);
                c.setRequestProperty("User-Agent", "USBNASLink/1.0");
                c.setRequestProperty("Accept", "*/*");
                if (has(cookie)) c.setRequestProperty("Cookie", Session.cookieHeader(cookie));
                if (have > 0) c.setRequestProperty("Range", "bytes=" + have + "-");
                int code = c.getResponseCode();
                if (code == 416) {
                    // 本地 .part 比服务端文件还长：删掉重来
                    have = 0;
                    //noinspection ResultOfMethodCallIgnored
                    local.delete();
                    continue;
                }
                if (code >= 400) { lastError = "HTTP " + code; return false; }
                boolean append = code == 206;
                if (!append) have = 0;
                String cr = c.getHeaderField("Content-Range");
                if (cr != null) {
                    int slash = cr.lastIndexOf('/');
                    if (slash > 0) {
                        try { total = Long.parseLong(cr.substring(slash + 1).trim()); }
                        catch (NumberFormatException ignored) { }
                    }
                }
                if (total < 0) {
                    long cl = headerLong(c, "Content-Length");
                    if (cl >= 0) total = append ? have + cl : cl;
                }
                OutputStream fos = new FileOutputStream(local, append);
                InputStream in = c.getInputStream();
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) {
                    fos.write(buf, 0, n);
                    have += n;
                    if (onStep != null) onStep.onStep(have, total > 0 ? total : have);
                }
                fos.flush();
                fos.close();
                in.close();
                if (total < 0 || have >= total) return true;
                // 服务端提前断流，下一轮继续 Range
            } catch (Throwable t) {
                lastError = describe(t);
                return false;
            } finally {
                if (c != null) c.disconnect();
            }
        }
        lastError = "续传轮次超限";
        return false;
    }

    /** putBlock 从 200/409 的 Range 头解析出的服务端实际偏移 */
    private static long serverHave = -1;

    /**
     * 断点上传到 {@code remotePath}。先查 status 对齐偏移，再分块 POST。
     * 一块 4MB，服务端回 200 就接着发下一块，回 409 就按它给的偏移重对齐。
     */
    public static boolean upload(String baseUrl, String cookie, String remotePath,
                                 File local, Step onStep, int timeoutMs) {
        lastError = "";
        if (!local.isFile()) { lastError = "源文件不存在"; return false; }
        long size = local.length();
        Status st = status(baseUrl, cookie, remotePath, size, timeoutMs);
        if (st != null && st.ok && st.complete) {
            if (onStep != null) onStep.onStep(size, size);
            return true;
        }
        long start = (st != null && st.ok && st.canResume) ? st.uploaded : 0;
        if (start > size) start = size;
        String base = trim(baseUrl);
        RandomAccessFile raf = null;
        try {
            raf = new RandomAccessFile(local, "r");
            int rounds = 0;
            while (start < size && rounds++ < 8192) {
                long end = Math.min(size, start + UPLOAD_CHUNK) - 1;
                long block = end - start + 1;
                int code = putBlock(base, cookie, remotePath, raf, start, end, block, size, timeoutMs);
                if (code == 201) {
                    if (onStep != null) onStep.onStep(size, size);
                    return true;
                }
                if (code == 200 || code == 409) {
                    long have = serverHave >= 0 ? serverHave : (end + 1);
                    if (have > size) have = size;
                    if (have <= start && code == 409) {
                        // 服务端退回了比我们更小的偏移且不会前进：认 409 的字面值，避免死循环
                        lastError = "上传偏移未前进: " + start + " -> " + have;
                        return false;
                    }
                    start = have;
                    if (onStep != null) onStep.onStep(start, size);
                    continue;
                }
                lastError = "POST 分块返回 HTTP " + code;
                return false;
            }
            return start >= size;
        } catch (Throwable t) {
            lastError = describe(t);
            return false;
        } finally {
            if (raf != null) {
                try { raf.close(); } catch (IOException ignored) { }
            }
        }
    }

    private static int putBlock(String base, String cookie, String remotePath, RandomAccessFile raf,
                                long start, long end, long block, long total, int timeoutMs)
            throws IOException {
        serverHave = -1;
        HttpURLConnection c = null;
        try {
            // 参数全放 query、body 裸字节、无自定义头 —— 与网页「简单请求」完全一致，
            // 避免手机 WebView 对带 Content-Range 的 PUT 直接 onerror（readyState=4/st=0）。
            String u = base + "/_upload/chunk?f=" + Session.pct(remotePath)
                    + "&start=" + start + "&size=" + total;
            c = (HttpURLConnection) new URL(u).openConnection();
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(CONNECT_TIMEOUT);
            c.setReadTimeout(timeoutMs);
            c.setRequestProperty("Content-Type", "application/octet-stream");
            c.setRequestProperty("User-Agent", "USBNASLink/1.0");
            if (has(cookie)) c.setRequestProperty("Cookie", Session.cookieHeader(cookie));
            c.setFixedLengthStreamingMode(block);
            OutputStream out = c.getOutputStream();
            raf.seek(start);
            byte[] buf = new byte[64 * 1024];
            long left = block;
            while (left > 0) {
                int want = (int) Math.min(buf.length, left);
                int n = raf.read(buf, 0, want);
                if (n <= 0) break;
                out.write(buf, 0, n);
                left -= n;
            }
            out.flush();
            out.close();
            int code = c.getResponseCode();
            String range = c.getHeaderField("Range");
            if (range != null && range.startsWith("bytes=0-")) {
                try { serverHave = Long.parseLong(range.substring(8).trim()) + 1; }
                catch (NumberFormatException ignored) { }
            }
            return code;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private static long headerLong(HttpURLConnection c, String key) {
        String v = c.getHeaderField(key);
        if (v == null) return -1;
        try { return Long.parseLong(v.trim()); }
        catch (NumberFormatException e) { return -1; }
    }

    private static String trim(String s) {
        if (s == null || s.isEmpty()) return "";
        return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }

    private static boolean has(String s) { return s != null && !s.isEmpty(); }

    private static boolean isTrue(Object o) {
        if (o instanceof Boolean) return (Boolean) o;
        if (o instanceof Number) return ((Number) o).intValue() != 0;
        if (o instanceof String) return "true".equalsIgnoreCase((String) o) || "1".equals(o);
        return false;
    }

    private static long num(Object o) {
        return o instanceof Number ? ((Number) o).longValue() : 0L;
    }

    private static String str(Object o) {
        return o instanceof String ? (String) o : null;
    }

    private static String describe(Throwable t) {
        String msg = t.getMessage();
        return t.getClass().getSimpleName() + (msg == null ? "" : ": " + msg);
    }
}
