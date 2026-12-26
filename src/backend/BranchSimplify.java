package backend;

import java.util.*;

/**
 * 识别后端先生成的短条件跳转与远跳转组合。目标距离足够近时，反转判断方向，
 * 让一条条件跳转直接到达目标。
 */
final class BranchSimplify {
    /**
     * 将相等与不等、小于零与大于等于零、小于等于零与大于零分别配对。路径互换时取互补条件，
     * 保持原来各输入到达的目标不变。
     */
    static String inverse(String operation) {
        return switch (operation) {
            case "beq" -> "bne"; case "bne" -> "beq";
            case "bltz" -> "bgez"; case "bgez" -> "bltz";
            case "blez" -> "bgtz"; case "bgtz" -> "blez";
            default -> null;
        };
    }
    /**
     * 先把标签映射到行号，再匹配条件分支、无条件跳转及紧接的内部标签。原条件成立会越过无条件跳转，
     * 条件不成立才去远端目标。
     * 当距离允许时，反转条件并直接跳向远端目标，这样原来跳过的路径自然顺序执行。删除多余的跳转、
     * 占位指令和内部标签。
     */
    static void run(StringBuilder text, BackendTrace trace) {
        List<String> lines = new ArrayList<>(Arrays.asList(text.toString().split("\n")));
        Map<String,Integer> labels = new HashMap<>();
        for (int i=0;i<lines.size();i++) {
            String line=lines.get(i).trim();
            if (line.endsWith(":")) labels.put(line.substring(0,line.length()-1),i);
        }
        for (int i=0;i+4<lines.size();i++) {
            String branch=lines.get(i).trim(), jump=lines.get(i+2).trim();
            int space=branch.indexOf(' ');
            String inverted=space<0?null:inverse(branch.substring(0,space));
            if (inverted == null ||
                !lines.get(i+1).trim().equals("nop") || !jump.startsWith("j ") ||
                !lines.get(i+3).trim().equals("nop")) continue;
            String local=branch.substring(branch.lastIndexOf(',')+1).trim();
            if (!local.startsWith("__sysy_branch_") || !lines.get(i+4).trim().equals(local+":")) continue;
            String target=jump.substring(2).trim();
            Integer destination=labels.get(target);
            // 用行数差乘 8 保守估计距离，给伪指令展开留余量。估计距离过大时保留原来的远跳转。
            if (destination==null || Math.abs(destination-i)*8L>32000) continue;
            lines.set(i, "    "+inverted+branch.substring(space,branch.lastIndexOf(',')+1)+" "+target);
            if (trace != null) trace.edit(i, branch + " / nop / " + jump + " / nop / " + local + ":",
                lines.get(i) + " / nop", true);
            // 先用空行标记待删位置，保持前面建立的标签行号有效。全部匹配完成后再统一压缩代码段。
            lines.set(i+2, ""); lines.set(i+3, ""); lines.set(i+4, "");
        }
        if (trace != null) trace.cleanup("BranchSimplify.run",
            lines.stream().map(line -> line.isEmpty() ? null : line).toArray(String[]::new), false);
        text.setLength(0);
        for (String line:lines) if (!line.isEmpty()) text.append(line).append('\n');
    }
}
