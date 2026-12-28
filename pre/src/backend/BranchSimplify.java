package backend;

import java.util.*;

/** 把先跳到近处、再跳向远处的组合缩短。目标在条件分支能到达的范围内时，只用一次判断就能选好路径。 */
final class BranchSimplify {
    /**
     * 为传入的条件分支寻找逻辑上互补的跳转操作，使原来靠跳转到达的路径可以改成顺序执行。
     * 取反必须覆盖相等边界，大于零的反面包含零。找不到准确的互补关系时返回空值，保留原跳转组合。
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
     * 缩短为远距离跳转预留的分支序列。第一个参数是完整代码段，此时能根据标签位置估计条件分支的距离。
     * 原条件成立时跳过紧随其后的无条件跳转，不成立时由无条件跳转到达目标。把条件取反，就能直接跳往后一个目标。
     * 只处理后端生成的专用局部标签，并为伪指令展开预留距离余量。目标太远或位置未知时保留原结构。
     * 化简成功后，顺序路径不再经过中间跳转，另一条路径也只需要执行一次分支判断。
     */
    static void run(StringBuilder text, BackendTrace trace) {
        List<String> lines = new ArrayList<>(Arrays.asList(text.toString().split("\n")));
        // 先把每个标签对应到原来的行号，后续不管向前跳还是向后跳，都能计算与目的地的距离。
        Map<String,Integer> labels = new HashMap<>();
        for (int i=0;i<lines.size();i++) {
            String line=lines.get(i).trim();
            if (line.endsWith(":")) labels.put(line.substring(0,line.length()-1),i);
        }
        for (int i=0;i+4<lines.size();i++) {
            // 识别第一条指令能否取反。只匹配中间隔着延迟槽、紧接无条件跳转的固定排列。
            String branch=lines.get(i).trim(), jump=lines.get(i+2).trim();
            int space=branch.indexOf(' ');
            String inverted=space<0?null:inverse(branch.substring(0,space));
            if (inverted == null ||
                !lines.get(i+1).trim().equals("nop") || !jump.startsWith("j ") ||
                !lines.get(i+3).trim().equals("nop")) continue;
            // 取条件跳转的最后一个操作数作为局部目标。还要核对它恰好落在这段组合的末尾，才能放心删掉局部标签。
            String local=branch.substring(branch.lastIndexOf(',')+1).trim();
            if (!local.startsWith("__sysy_branch_") || !lines.get(i+4).trim().equals(local+":")) continue;
            String target=jump.substring(2).trim();
            Integer destination=labels.get(target);
            // 一行伪指令可能展开成多条机器指令。用行距乘八估算距离，目标不明或距离太远就保留原来的跳法。
            if (destination==null || Math.abs(destination-i)*8L>32000) continue;
            // 保留原来参加判断的寄存器，同时更换跳转方向和目的地。条件反过来以后，跳向的是原无条件跳转的目标。
            lines.set(i, "    "+inverted+branch.substring(space,branch.lastIndexOf(',')+1)+" "+target);
            if (trace != null) trace.edit(i, branch + " / nop / " + jump + " / nop / " + local + ":",
                lines.get(i) + " / nop", true);
            // 先清空多余的跳转、占位指令和临时标签，避免后面的行号跟着移动。全部检查完再去掉空行。
            lines.set(i+2, ""); lines.set(i+3, ""); lines.set(i+4, "");
        }
        if (trace != null) trace.cleanup("BranchSimplify.run",
            lines.stream().map(line -> line.isEmpty() ? null : line).toArray(String[]::new), false);
        text.setLength(0);
        for (String line:lines) if (!line.isEmpty()) text.append(line).append('\n');
    }
}
