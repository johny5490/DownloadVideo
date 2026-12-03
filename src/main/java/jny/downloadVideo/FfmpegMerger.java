package jny.downloadVideo;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.logging.Logger;

import java.util.concurrent.TimeUnit;

/**
 * 使用 ffmpeg 將已下載的 MPEG-TS 分段合併成 MP4 檔案。
 */
public final class FfmpegMerger {

    private static final Logger LOG = Logger.getLogger(FfmpegMerger.class.getName());

    private FfmpegMerger() {
    }

    private static String ffmpegPath() {
        String env = System.getenv("FFMPEG_PATH");
        if (env != null && !env.isBlank()) {
            return env;
        }
        return "C:\\testProject\\AutoSrt\\tools\\ffmpeg.exe";
    }

    public static void merge(List<Path> segments, Path output) throws IOException, InterruptedException {
        Path listFile = output.getParent().resolve("ffmpeg_concat_list.txt");
        StringBuilder sb = new StringBuilder();
        sb.append("ffconcat version 1.0\n");
        for (Path p : segments) {
            sb.append("file '").append(p.toAbsolutePath().toString().replace('\\', '/')).append("'\n");
        }
        Files.writeString(listFile, sb.toString());

        ProcessBuilder pb = new ProcessBuilder(
                ffmpegPath(),
                "-y",
                "-f", "concat", "-safe", "0",
                "-i", listFile.toString(),
                "-c", "copy",
                output.toString());
        pb.redirectErrorStream(true);
        Process proc = pb.start();
        StringBuilder procOutput = new StringBuilder();
        Thread reader = new Thread(() -> {
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    procOutput.append(line).append('\n');
                }
            } catch (Exception ignored) {
                // ignore
            }
        });
        reader.setDaemon(true);
        reader.start();
        boolean finished = proc.waitFor(30, TimeUnit.MINUTES);
        reader.join(TimeUnit.SECONDS.toMillis(15));
        if (!finished || proc.isAlive()) {
            proc.destroyForcibly();
            throw new IOException("ffmpeg 合併逾時");
        }
        if (proc.exitValue() != 0) {
            String error = "ffmpeg 合併失敗 (exit code: " + proc.exitValue() + ")，ffmpeg 輸出如下:\n"
                    + procOutput;
            throw new IOException(error);
        }
        Files.deleteIfExists(listFile);
        LOG.info("ffmpeg 合併完成: " + output);
    }
}
