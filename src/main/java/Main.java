import java.io.File;
import java.io.FileOutputStream;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

public class Main {
    static Map<Integer, Process> jobProcesses = new LinkedHashMap<>();
    static Map<Integer, String> jobNames = new LinkedHashMap<>();
    static int currentJob = -1;
    static int previousJob = -1;
    static final List<String> BUILTINS_LIST = List.of("echo", "exit", "type", "pwd", "cd", "jobs");

    public static void main(String[] args) throws Exception {
        Set<String> builtins = new java.util.HashSet<>(BUILTINS_LIST);
        File currentDir = new File(System.getProperty("user.dir"));

        new ProcessBuilder("sh", "-c", "stty -echo -icanon min 1").inheritIO().start().waitFor();

        while (true) {
            reapJobs();

            System.out.print("$ ");
            System.out.flush();

            StringBuilder inputBuilder = new StringBuilder();
            while (true) {
                int ch = System.in.read();
                if (ch == '\n' || ch == '\r') {
                    System.out.println();
                    break;
                } else if (ch == '\t') {
                    String current = inputBuilder.toString();
                    List<String> matches = new ArrayList<>();
                    for (String b : BUILTINS_LIST) {
                        if (b.startsWith(current)) matches.add(b);
                    }
                    String pathEnv = System.getenv("PATH");
                    if (pathEnv != null) {
                        for (String dir : pathEnv.split(":")) {
                            File d = new File(dir);
                            if (d.isDirectory() && d.listFiles() != null) {
                                for (File f : d.listFiles()) {
                                    if (f.getName().startsWith(current) && f.canExecute()) {
                                        if (!matches.contains(f.getName())) matches.add(f.getName());
                                    }
                                }
                            }
                        }
                    }
                    if (matches.size() == 1) {
                        String completed = matches.get(0) + " ";
                        System.out.print("\r$ " + completed);
                        System.out.flush();
                        inputBuilder = new StringBuilder(completed);
                    } else {
                        System.out.print("\007");
                        System.out.flush();
                    }
                } else if (ch == 127 || ch == '\b') {
                    if (inputBuilder.length() > 0) {
                        inputBuilder.deleteCharAt(inputBuilder.length() - 1);
                        System.out.print("\b \b");
                        System.out.flush();
                    }
                } else {
                    inputBuilder.append((char) ch);
                    System.out.print((char) ch);
                    System.out.flush();
                }
            }

            String input = inputBuilder.toString().trim();
            if (input.isEmpty()) continue;

            if (input.contains("|")) {
                handlePipeline(input, currentDir);
                continue;
            }

            boolean isBackground = false;
            if (input.endsWith("&")) {
                isBackground = true;
                input = input.substring(0, input.length() - 1).trim();
            }

            List<String> tokens = parseArgs(input);
            if (tokens.isEmpty()) continue;

            String stdoutFile = null;
            boolean appendStdout = false;
            String stderrFile = null;
            boolean appendStderr = false;
            List<String> cmdTokens = new ArrayList<>();

            for (int i = 0; i < tokens.size(); i++) {
                String t = tokens.get(i);
                if ((t.equals(">") || t.equals("1>")) && i + 1 < tokens.size()) {
                    stdoutFile = tokens.get(++i);
                } else if ((t.equals(">>") || t.equals("1>>")) && i + 1 < tokens.size()) {
                    stdoutFile = tokens.get(++i); appendStdout = true;
                } else if (t.equals("2>") && i + 1 < tokens.size()) {
                    stderrFile = tokens.get(++i);
                } else if (t.equals("2>>") && i + 1 < tokens.size()) {
                    stderrFile = tokens.get(++i); appendStderr = true;
                } else {
                    cmdTokens.add(t);
                }
            }

            if (cmdTokens.isEmpty()) continue;
            String cmd = cmdTokens.get(0);

            if (cmd.equals("exit")) {
                System.exit(0);
            } else if (cmd.equals("jobs")) {
                printJobs();
            } else if (cmd.equals("echo")) {
                String out = String.join(" ", cmdTokens.subList(1, cmdTokens.size()));
                if (stdoutFile != null) {
                    try (PrintStream ps = new PrintStream(new FileOutputStream(stdoutFile, appendStdout))) { ps.println(out); }
                } else { System.out.println(out); }
                if (stderrFile != null) new FileOutputStream(stderrFile, appendStderr).close();
            } else if (cmd.equals("pwd")) {
                String out = currentDir.getAbsolutePath();
                if (stdoutFile != null) {
                    try (PrintStream ps = new PrintStream(new FileOutputStream(stdoutFile, appendStdout))) { ps.println(out); }
                } else { System.out.println(out); }
                if (stderrFile != null) new FileOutputStream(stderrFile, appendStderr).close();
            } else if (cmd.equals("cd")) {
                String path = cmdTokens.size() > 1 ? cmdTokens.get(1) : "~";
                if (path.equals("~")) path = System.getenv("HOME");
                File newDir = new File(path);
                if (!newDir.isAbsolute()) newDir = new File(currentDir, path);
                newDir = newDir.getCanonicalFile();
                if (newDir.exists() && newDir.isDirectory()) { currentDir = newDir; }
                else { System.out.println("cd: " + path + ": No such file or directory"); }
            } else if (cmd.equals("type")) {
                String arg = cmdTokens.size() > 1 ? cmdTokens.get(1) : "";
                String out = builtins.contains(arg) ? arg + " is a shell builtin" :
                    (findInPath(arg) != null ? arg + " is " + findInPath(arg) : arg + ": not found");
                if (stdoutFile != null) {
                    try (PrintStream ps = new PrintStream(new FileOutputStream(stdoutFile, appendStdout))) { ps.println(out); }
                } else { System.out.println(out); }
                if (stderrFile != null) new FileOutputStream(stderrFile, appendStderr).close();
            } else {
                String p = findInPath(cmd);
                if (p != null) {
                    ProcessBuilder pb = new ProcessBuilder(cmdTokens);
                    pb.directory(currentDir);
                    pb.environment().put("PATH", System.getenv("PATH"));
                    if (isBackground) {
                        pb.redirectOutput(ProcessBuilder.Redirect.INHERIT);
                        pb.redirectError(ProcessBuilder.Redirect.INHERIT);
                        pb.redirectInput(ProcessBuilder.Redirect.INHERIT);
                        Process proc = pb.start();
                        int jobId = getNextJobId();
                        jobProcesses.put(jobId, proc);
                        jobNames.put(jobId, String.join(" ", cmdTokens));
                        previousJob = currentJob;
                        currentJob = jobId;
                        System.out.println("[" + jobId + "] " + proc.pid());
                    } else {
                        pb.redirectOutput(stdoutFile != null ? (appendStdout ? ProcessBuilder.Redirect.appendTo(new File(stdoutFile)) : ProcessBuilder.Redirect.to(new File(stdoutFile))) : ProcessBuilder.Redirect.INHERIT);
                        pb.redirectError(stderrFile != null ? (appendStderr ? ProcessBuilder.Redirect.appendTo(new File(stderrFile)) : ProcessBuilder.Redirect.to(new File(stderrFile))) : ProcessBuilder.Redirect.INHERIT);
                        pb.redirectInput(ProcessBuilder.Redirect.INHERIT);
                        Process proc = pb.start();
                        proc.waitFor();
                    }
                } else {
                    System.out.println(cmd + ": command not found");
                }
            }
        }
    }

    static int getNextJobId() {
        int id = 1;
        while (jobNames.containsKey(id)) {
            id++;
        }
        return id;
    }

    static void printJobs() {
        List<Integer> jobIds = new ArrayList<>(jobNames.keySet());
        List<Integer> toRemove = new ArrayList<>();

        for (int id : jobIds) {
            Process proc = jobProcesses.get(id);
            String marker = (id == currentJob) ? "+" : (id == previousJob) ? "-" : " ";
            if (proc.isAlive()) {
                System.out.printf("[%d]%s  Running                 %s &%n", id, marker, jobNames.get(id));
            } else {
                System.out.printf("[%d]%s  Done                    %s%n", id, marker, jobNames.get(id));
                toRemove.add(id);
            }
        }

        for (int id : toRemove) {
            jobProcesses.remove(id);
            jobNames.remove(id);
            reassignMarkers(id);
        }
    }

    static void reapJobs() {
        List<Integer> toReap = new ArrayList<>();
        for (int id : jobNames.keySet()) {
            if (!jobProcesses.get(id).isAlive()) toReap.add(id);
        }
        for (int id : toReap) {
            String marker = (id == currentJob) ? "+" : (id == previousJob) ? "-" : " ";
            System.out.printf("[%d]%s  Done                    %s%n", id, marker, jobNames.get(id));
            jobProcesses.remove(id);
            jobNames.remove(id);
            reassignMarkers(id);
        }
    }

    static void reassignMarkers(int removedId) {
        if (removedId == currentJob) {
            currentJob = previousJob;
            previousJob = -1;
            List<Integer> remaining = new ArrayList<>(jobNames.keySet());
            for (int i = remaining.size() - 1; i >= 0; i--) {
                if (remaining.get(i) != currentJob) {
                    previousJob = remaining.get(i);
                    break;
                }
            }
        } else if (removedId == previousJob) {
            previousJob = -1;
            List<Integer> remaining = new ArrayList<>(jobNames.keySet());
            for (int i = remaining.size() - 1; i >= 0; i--) {
                if (remaining.get(i) != currentJob) {
                    previousJob = remaining.get(i);
                    break;
                }
            }
        }
    }

    static void handlePipeline(String input, File currentDir) throws Exception {
        String[] segments = input.split("\\|");
        List<List<String>> commands = new ArrayList<>();
        for (String seg : segments) {
            List<String> tokens = parseArgs(seg.trim());
            if (!tokens.isEmpty()) commands.add(tokens);
        }
        List<ProcessBuilder> builders = new ArrayList<>();
        for (List<String> cmdTokens : commands) {
            String cmd = cmdTokens.get(0);
            String path = findInPath(cmd);
            List<String> fullCmd = new ArrayList<>();
            if (path != null) {
                fullCmd.add(cmd);
                fullCmd.addAll(cmdTokens.subList(1, cmdTokens.size()));
            } else {
                fullCmd.add("sh");
                fullCmd.add("-c");
                fullCmd.add(String.join(" ", cmdTokens));
            }
            ProcessBuilder pb = new ProcessBuilder(fullCmd);
            pb.directory(currentDir);
            pb.environment().put("PATH", System.getenv("PATH"));
            pb.redirectError(ProcessBuilder.Redirect.INHERIT);
            builders.add(pb);
        }
        builders.get(0).redirectInput(ProcessBuilder.Redirect.INHERIT);
        builders.get(builders.size() - 1).redirectOutput(ProcessBuilder.Redirect.INHERIT);

        List<Process> processes = ProcessBuilder.startPipeline(builders);
        for (Process p : processes) p.waitFor();
        System.out.flush();
    }

    static List<String> parseArgs(String input) {
        List<String> tokens = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        int i = 0;
        while (i < input.length()) {
            char c = input.charAt(i);
            if (c == '\\') {
                i++;
                if (i < input.length()) { current.append(input.charAt(i)); i++; }
            } else if (c == '\'') {
                i++;
                while (i < input.length() && input.charAt(i) != '\'') { current.append(input.charAt(i)); i++; }
                i++;
            } else if (c == '"') {
                i++;
                while (i < input.length() && input.charAt(i) != '"') {
                    char d = input.charAt(i);
                    if (d == '\\' && i + 1 < input.length()) {
                        char next = input.charAt(i + 1);
                        if (next == '"' || next == '\\' || next == '$' || next == '`') {
                            current.append(next); i += 2;
                        } else { current.append(d); i++; }
                    } else { current.append(d); i++; }
                }
                i++;
            } else if (c == ' ') {
                if (current.length() > 0) { tokens.add(current.toString()); current = new StringBuilder(); }
                i++;
            } else {
                current.append(c); i++;
            }
        }
        if (current.length() > 0) tokens.add(current.toString());
        return tokens;
    }

    static String findInPath(String cmd) {
        String pathEnv = System.getenv("PATH");
        if (pathEnv == null) return null;
        for (String dir : pathEnv.split(":")) {
            File f = new File(dir, cmd);
            if (f.exists() && f.canExecute()) return f.getAbsolutePath();
        }
        return null;
    }
}