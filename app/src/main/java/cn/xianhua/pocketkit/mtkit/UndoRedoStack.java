package cn.xianhua.pocketkit.mtkit;

import android.text.Editable;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * 轻量合并式文本撤销 / 重做历史栈。
 * 支持连续单字符输入在短时间窗口内自动聚合为一个编辑事务，并严格限制总步数与字符内存预算。
 */
public final class UndoRedoStack {
    private static final int MAX_STEPS = 100;
    private static final int MAX_TOTAL_CHARS = 2 * 1024 * 1024;
    private static final long MERGE_WINDOW_MS = 650L;

    private final Deque<EditOp> undoStack = new ArrayDeque<>();
    private final Deque<EditOp> redoStack = new ArrayDeque<>();
    private int bufferedChars = 0;
    private boolean applying = false;

    public static final class EditOp {
        int start;
        String before;
        String after;
        long timeMs;

        EditOp(int start, String before, String after, long timeMs) {
            this.start = start;
            this.before = before;
            this.after = after;
            this.timeMs = timeMs;
        }

        int weight() {
            return before.length() + after.length();
        }
    }

    /** 当前是否正由撤销/重做栈自身回放修改（供 TextWatcher 跳过重复入栈） */
    public boolean isApplying() {
        return applying;
    }

    /** 记录一次真实的编辑变更 */
    public void record(int start, String before, String after) {
        if (applying) return;
        if (before.equals(after)) return;

        // 清空重做栈并回收配额
        while (!redoStack.isEmpty()) {
            bufferedChars -= redoStack.pop().weight();
        }

        long now = System.currentTimeMillis();
        EditOp top = undoStack.peek();
        if (top != null && (now - top.timeMs) <= MERGE_WINDOW_MS) {
            // 连续输入单字符（不含换行）自动合并到栈顶事务
            if (before.isEmpty() && after.length() == 1 && after.charAt(0) != '\n'
                    && top.before.isEmpty() && start == top.start + top.after.length()) {
                top.after = top.after + after;
                top.timeMs = now;
                bufferedChars += 1;
                trimBudget();
                return;
            }
            // 连续退格单字符自动合并
            if (after.isEmpty() && before.length() == 1 && before.charAt(0) != '\n'
                    && top.after.isEmpty() && start + 1 == top.start) {
                top.start = start;
                top.before = before + top.before;
                top.timeMs = now;
                bufferedChars += 1;
                trimBudget();
                return;
            }
        }

        EditOp op = new EditOp(start, before, after, now);
        undoStack.push(op);
        bufferedChars += op.weight();
        trimBudget();
    }

    public boolean canUndo() {
        return !undoStack.isEmpty();
    }

    public boolean canRedo() {
        return !redoStack.isEmpty();
    }

    /** 执行一步撤销，返回操作后的建议光标偏移（无法撤销返回 -1） */
    public int undo(Editable editable) {
        if (undoStack.isEmpty() || editable == null) return -1;
        EditOp op = undoStack.pop();
        applying = true;
        try {
            int safeStart = Math.max(0, Math.min(op.start, editable.length()));
            int safeEnd = Math.max(safeStart, Math.min(safeStart + op.after.length(), editable.length()));
            editable.replace(safeStart, safeEnd, op.before);
            redoStack.push(op);
            return Math.min(editable.length(), safeStart + op.before.length());
        } finally {
            applying = false;
        }
    }

    /** 执行一步重做，返回操作后的建议光标偏移（无法重做返回 -1） */
    public int redo(Editable editable) {
        if (redoStack.isEmpty() || editable == null) return -1;
        EditOp op = redoStack.pop();
        applying = true;
        try {
            int safeStart = Math.max(0, Math.min(op.start, editable.length()));
            int safeEnd = Math.max(safeStart, Math.min(safeStart + op.before.length(), editable.length()));
            editable.replace(safeStart, safeEnd, op.after);
            undoStack.push(op);
            return Math.min(editable.length(), safeStart + op.after.length());
        } finally {
            applying = false;
        }
    }

    /** 清空全部撤销与重做记录 */
    public void clear() {
        undoStack.clear();
        redoStack.clear();
        bufferedChars = 0;
    }

    private void trimBudget() {
        while (undoStack.size() > MAX_STEPS || (bufferedChars > MAX_TOTAL_CHARS && undoStack.size() > 1)) {
            EditOp oldest = undoStack.removeLast();
            bufferedChars = Math.max(0, bufferedChars - oldest.weight());
        }
    }
}
