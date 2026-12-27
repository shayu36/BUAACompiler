package backend;

import java.util.*;

/** 把先跳到近处、再跳向远处的组合缩短。目标在条件分支能到达的范围内时，只用一次判断就能选好路径。 */
final class BranchSimplify {
    /** 把每个跳转条件换成它的反面。原来相等时越过跳转，改写后就应在不相等时直接跳向目标。 */
    static String inverse(String operation) {
        return switch (operation) {
            case "beq" -> "bne"; case "bne" -> "beq";
            case "bltz" -> "bgez"; case "bgez" -> "bltz";
            case "blez" -> "bgtz"; case "bgtz" -> "blez";
            default -> null;
        };
    }
    /**
     * 先记下各标签的位置，再找出条件跳转、空操作、无条件跳转、空操作和临时标签相连的片段。
     * 原条件成立时越过无条件跳转。反转条件并直接跳往原目标，另一条路径就能顺序执行。
     */
    static void run(StringBuilder text) {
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
            // 一行伪指令可能展开成多条机器指令。用行距乘八估算距离，目标不明或距离太远就保留原来的跳法。
            if (destination==null || Math.abs(destination-i)*8L>32000) continue;
            lines.set(i, "    "+inverted+branch.substring(space,branch.lastIndexOf(',')+1)+" "+target);

            // 先清空多余的跳转、占位指令和临时标签，避免后面的行号跟着移动。全部检查完再去掉空行。
            lines.set(i+2, ""); lines.set(i+3, ""); lines.set(i+4, "");
        }

        text.setLength(0);
        for (String line:lines) if (!line.isEmpty()) text.append(line).append('\n');
    }
}
