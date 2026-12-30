package cn.shenji.web.workspace;

import java.util.ArrayList;
import java.util.List;

public final class WorkspaceDiff {
    private static final int MAX_DIFF_LINES = 1800;

    private WorkspaceDiff() {}

    static Result compare(String fromVersionId, String toVersionId, String before, String after) {
        String[] oldLines = before.split("\n", -1);
        String[] newLines = after.split("\n", -1);
        if (oldLines.length > MAX_DIFF_LINES || newLines.length > MAX_DIFF_LINES) {
            return new Result(fromVersionId, toVersionId, !before.equals(after), true, List.of());
        }

        int[][] shared = new int[oldLines.length + 1][newLines.length + 1];
        for (int oldIndex = oldLines.length - 1; oldIndex >= 0; oldIndex--) {
            for (int newIndex = newLines.length - 1; newIndex >= 0; newIndex--) {
                shared[oldIndex][newIndex] = oldLines[oldIndex].equals(newLines[newIndex])
                        ? 1 + shared[oldIndex + 1][newIndex + 1]
                        : Math.max(shared[oldIndex + 1][newIndex], shared[oldIndex][newIndex + 1]);
            }
        }

        List<Line> lines = new ArrayList<>();
        int oldIndex = 0;
        int newIndex = 0;
        while (oldIndex < oldLines.length || newIndex < newLines.length) {
            if (oldIndex < oldLines.length && newIndex < newLines.length && oldLines[oldIndex].equals(newLines[newIndex])) {
                lines.add(new Line("equal", oldLines[oldIndex], oldIndex + 1, newIndex + 1));
                oldIndex++;
                newIndex++;
            } else if (oldIndex < oldLines.length &&
                    (newIndex == newLines.length || shared[oldIndex + 1][newIndex] >= shared[oldIndex][newIndex + 1])) {
                lines.add(new Line("remove", oldLines[oldIndex], oldIndex + 1, null));
                oldIndex++;
            } else {
                lines.add(new Line("add", newLines[newIndex], null, newIndex + 1));
                newIndex++;
            }
        }
        return new Result(fromVersionId, toVersionId, !before.equals(after), false, List.copyOf(lines));
    }

    public record Result(String fromVersionId, String toVersionId, boolean changed, boolean limited, List<Line> lines) {}

    public record Line(String type, String line, Integer beforeLine, Integer afterLine) {}
}
