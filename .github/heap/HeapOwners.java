import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class HeapOwners {
  static ByteBuffer b;
  static final Map<Long, String> strings = new HashMap<>();
  static final Map<Long, String> classNames = new HashMap<>();
  static final Map<Integer, String> classBySerial = new HashMap<>();
  static final Map<Long, String> frames = new HashMap<>();
  static final Map<Integer, long[]> traces = new HashMap<>();
  static final Map<Long, ClassInfo> classes = new HashMap<>();
  static final Map<Integer, Long> threadObjects = new LinkedHashMap<>();
  static final Map<Integer, Integer> threadTraces = new HashMap<>();
  static final Map<Integer, List<long[]>> locals = new HashMap<>();
  static final List<Long> globalRoots = new ArrayList<>();
  static long[] ids = new long[1 << 20];
  static int[] offsets = new int[1 << 20];
  static byte[] owner;
  static int count;
  static int[] table;
  static int mask;

  static final class ClassInfo {
    long parent;
    int fieldBytes;
    List<long[]> fields = new ArrayList<>();
    List<Long> statics = new ArrayList<>();
  }

  static int size(int type) {
    return switch (type) {
      case 2, 7, 11 -> 8;
      case 4, 8 -> 1;
      case 5, 9 -> 2;
      case 6, 10 -> 4;
      default -> throw new IllegalStateException("type " + type);
    };
  }

  static void add(long id, int offset) {
    if (count == ids.length) {
      ids = Arrays.copyOf(ids, count * 2);
      offsets = Arrays.copyOf(offsets, count * 2);
    }
    ids[count] = id;
    offsets[count++] = offset;
  }

  static int hash(long id) {
    long h = (id >>> 3) * 0x9E3779B97F4A7C15L;
    return (int) (h >>> 32) & mask;
  }

  static int find(long id) {
    if (id == 0) return -1;
    for (int slot = hash(id); table[slot] != 0; slot = (slot + 1) & mask)
      if (ids[table[slot] - 1] == id) return table[slot] - 1;
    return -1;
  }

  static void segment(int end) {
    while (b.position() < end) {
      int at = b.position();
      int tag = b.get() & 0xFF;
      switch (tag) {
        case 0x01 -> { globalRoots.add(b.getLong()); b.getLong(); }
        case 0x02, 0x03 -> {
          long id = b.getLong(); int thread = b.getInt(); int frame = b.getInt();
          locals.computeIfAbsent(thread, k -> new ArrayList<>()).add(new long[] {id, frame});
        }
        case 0x04, 0x06 -> { b.getLong(); b.getInt(); }
        case 0x05, 0x07, 0xFF -> globalRoots.add(b.getLong());
        case 0x08 -> {
          long id = b.getLong(); int thread = b.getInt();
          threadObjects.put(thread, id); threadTraces.put(thread, b.getInt());
        }
        case 0x20 -> classDump();
        case 0x21 -> { add(b.getLong(), at); b.getInt(); b.getLong(); int n = b.getInt(); b.position(b.position() + n); }
        case 0x22 -> { add(b.getLong(), at); b.getInt(); int n = b.getInt(); b.getLong(); b.position(b.position() + n * 8); }
        case 0x23 -> { add(b.getLong(), at); b.getInt(); int n = b.getInt(); int t = b.get(); b.position(b.position() + n * size(t)); }
        default -> throw new IllegalStateException("tag " + tag + " at " + at);
      }
    }
  }

  static void classDump() {
    ClassInfo info = new ClassInfo();
    long id = b.getLong(); b.getInt(); info.parent = b.getLong();
    b.position(b.position() + 5 * 8); b.getInt();
    int pool = b.getShort() & 0xFFFF;
    for (int i = 0; i < pool; i++) { b.getShort(); int t = b.get(); b.position(b.position() + size(t)); }
    int statics = b.getShort() & 0xFFFF;
    for (int i = 0; i < statics; i++) {
      b.getLong(); int t = b.get();
      if (t == 2) info.statics.add(b.getLong()); else b.position(b.position() + size(t));
    }
    int fields = b.getShort() & 0xFFFF;
    for (int i = 0; i < fields; i++) { long name = b.getLong(); int t = b.get(); info.fields.add(new long[] {name, t}); info.fieldBytes += t == 2 ? 4 : size(t); }
    classes.put(id, info);
  }

  static String type(int index) {
    int at = offsets[index];
    int tag = b.get(at) & 0xFF;
    if (tag == 0x21) return classNames.getOrDefault(b.getLong(at + 13), "?");
    if (tag == 0x22) return classNames.getOrDefault(b.getLong(at + 17), "?");
    return switch (b.get(at + 17)) { case 4 -> "boolean[]"; case 5 -> "char[]"; case 6 -> "float[]"; case 7 -> "double[]"; case 8 -> "byte[]"; case 9 -> "short[]"; case 10 -> "int[]"; default -> "long[]"; };
  }

  static long shallow(int index) {
    int at = offsets[index];
    int tag = b.get(at) & 0xFF;
    long size;
    if (tag == 0x21) {
      size = 12;
      for (ClassInfo c = classes.get(b.getLong(at + 13)); c != null; c = classes.get(c.parent)) size += c.fieldBytes;
    } else if (tag == 0x22) size = 16 + 4L * b.getInt(at + 13);
    else size = 16 + (long) b.getInt(at + 13) * size(b.get(at + 17));
    return (size + 7) & ~7L;
  }

  interface Ref { void to(long id); }

  static void refs(int index, Ref ref) {
    int at = offsets[index];
    int tag = b.get(at) & 0xFF;
    if (tag == 0x21) {
      long cls = b.getLong(at + 13); int p = at + 25;
      boolean weak = classNames.getOrDefault(cls, "").matches("java/lang/ref/(Weak|Soft|Phantom).*|.*WeakHashMap\\$Entry|java/lang/ThreadLocal\\$ThreadLocalMap\\$Entry");
      for (ClassInfo c = classes.get(cls); c != null; c = classes.get(c.parent))
        for (long[] f : c.fields) {
          if (f[1] == 2) {
            long to = b.getLong(p);
            if (!(weak && "referent".equals(strings.get(f[0])))) ref.to(to);
            p += 8;
          } else p += size((int) f[1]);
        }
    } else if (tag == 0x22) {
      int n = b.getInt(at + 13);
      for (int i = 0; i < n; i++) ref.to(b.getLong(at + 25 + i * 8));
    }
  }

  static long field(int index, String name) {
    int at = offsets[index]; int p = at + 25;
    for (ClassInfo c = classes.get(b.getLong(at + 13)); c != null; c = classes.get(c.parent))
      for (long[] f : c.fields) {
        if (name.equals(strings.get(f[0])) && f[1] == 2) return b.getLong(p);
        p += f[1] == 2 ? 8 : size((int) f[1]);
      }
    return 0;
  }

  static String text(long id) {
    int s = find(id);
    if (s < 0) return "?";
    int v = find(field(s, "value"));
    if (v < 0) return "?";
    int n = b.getInt(offsets[v] + 13); byte[] raw = new byte[n];
    for (int i = 0; i < n; i++) raw[i] = b.get(offsets[v] + 18 + i);
    return new String(raw, StandardCharsets.ISO_8859_1);
  }

  static long mark(List<Long> roots, String label, List<String> out) {
    int[] stack = new int[1 << 16]; int top = 0; long total = 0; long big = 0;
    Map<String, long[]> byType = new HashMap<>();
    int[][] holder = {stack}; int[] h = {0};
    Ref push = id -> {
      int i = find(id);
      if (i >= 0 && owner[i] == 0) {
        owner[i] = 1;
        if (h[0] == holder[0].length) holder[0] = Arrays.copyOf(holder[0], h[0] * 2);
        holder[0][h[0]++] = i;
      }
    };
    for (long root : roots) push.to(root);
    while (h[0] > 0) {
      int i = holder[0][--h[0]];
      long size = shallow(i); total += size;
      if (size >= 512 * 1024) big += size;
      long[] sum = byType.computeIfAbsent(type(i), k -> new long[2]); sum[0] += size; sum[1]++;
      refs(i, push);
    }
    if (total >= 1 << 20) {
      StringBuilder line = new StringBuilder("OWNER %6.1fMB (512KB 이상 배열 %.1fMB) %s%n".formatted(total / 1048576.0, big / 1048576.0, label));
      byType.entrySet().stream().sorted((x, y) -> Long.compare(y.getValue()[0], x.getValue()[0])).limit(7)
          .forEach(e -> line.append("        %6.1fMB %,9d %s%n".formatted(e.getValue()[0] / 1048576.0, e.getValue()[1], e.getKey())));
      out.add(line.toString());
    }
    return total;
  }

  public static void main(String[] args) throws Exception {
    try (FileChannel file = FileChannel.open(Path.of(args[0]), StandardOpenOption.READ)) {
      b = file.map(FileChannel.MapMode.READ_ONLY, 0, file.size());
    }
    while (b.get() != 0) {}
    if (b.getInt() != 8) throw new IllegalStateException("id size");
    b.getLong();
    while (b.remaining() >= 9) {
      int tag = b.get() & 0xFF; b.getInt(); int length = b.getInt(); int end = b.position() + length;
      switch (tag) {
        case 0x01 -> { long id = b.getLong(); byte[] raw = new byte[length - 8]; b.get(raw); strings.put(id, new String(raw, StandardCharsets.UTF_8)); }
        case 0x02 -> { int serial = b.getInt(); long id = b.getLong(); b.getInt(); String name = strings.get(b.getLong()); classNames.put(id, name); classBySerial.put(serial, name); }
        case 0x04 -> { long id = b.getLong(); String method = strings.get(b.getLong()); b.getLong(); b.getLong(); String cls = classBySerial.get(b.getInt()); frames.put(id, cls + "." + method + ":" + b.getInt()); }
        case 0x05 -> { int serial = b.getInt(); b.getInt(); int n = b.getInt(); long[] f = new long[n]; for (int i = 0; i < n; i++) f[i] = b.getLong(); traces.put(serial, f); }
        case 0x0C, 0x1C -> segment(end);
        default -> {}
      }
      b.position(end);
    }
    int capacity = Integer.highestOneBit(Math.max(16, count)) * 4; table = new int[capacity]; mask = capacity - 1; owner = new byte[count];
    for (int i = 0; i < count; i++) { int slot = hash(ids[i]); while (table[slot] != 0) slot = (slot + 1) & mask; table[slot] = i + 1; }
    long all = 0; long large = 0; long regions = 0; int largeCount = 0;
    Map<String, long[]> histogram = new HashMap<>();
    Map<String, long[]> sizes = new HashMap<>();
    List<Long> held = new ArrayList<>(); List<Long> snapshots = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      long size = shallow(i); String type = type(i); all += size;
      long[] sum = histogram.computeIfAbsent(type, k -> new long[2]); sum[0] += size; sum[1]++;
      if (size >= 512 * 1024) {
        large += size; largeCount++; regions += (size + 1048575) >> 20;
        long[] s = sizes.computeIfAbsent(type + " " + (size >> 20) + "MB대", k -> new long[2]); s[0] += size; s[1]++;
      }
      if (type.endsWith("DirectImportHeapIntegrationTest")) held.add(field(i, "ballast"));
      if (type.endsWith("ImportPreviewService")) { snapshots.add(field(i, "snapshots")); snapshots.add(field(i, "inFlight")); }
    }
    System.out.printf("HEAP 객체 %,d개, 얕은 크기 합 %.1fMB, 512KB 이상 배열 %d개 %.1fMB(1MB 영역 %d개)%n", count, all / 1048576.0, largeCount, large / 1048576.0, regions);
    histogram.entrySet().stream().sorted((x, y) -> Long.compare(y.getValue()[0], x.getValue()[0])).limit(25).forEach(e -> System.out.printf("CLASS %7.1fMB %,10d %s%n", e.getValue()[0] / 1048576.0, e.getValue()[1], e.getKey()));
    sizes.entrySet().stream().sorted((x, y) -> Long.compare(y.getValue()[0], x.getValue()[0])).limit(20).forEach(e -> System.out.printf("LARGE %7.1fMB %,6d %s%n", e.getValue()[0] / 1048576.0, e.getValue()[1], e.getKey()));
    List<String> out = new ArrayList<>(); long reached = 0;
    reached += mark(held, "시험이 잡아 둔 양", out);
    reached += mark(snapshots, "미리보기 결과 보관", out);
    List<Long> app = new ArrayList<>(globalRoots);
    for (ClassInfo c : classes.values()) app.addAll(c.statics);
    reached += mark(app, "앱과 시험 틀(정적 필드와 전역)", out);
    for (var e : threadObjects.entrySet()) {
      int t = find(e.getValue()); if (t < 0) continue;
      String name = text(field(t, "name")); List<Long> roots = new ArrayList<>(); roots.add(e.getValue());
      for (long[] l : locals.getOrDefault(e.getKey(), List.of())) roots.add(l[0]);
      StringBuilder stack = new StringBuilder(); int shown = 0; int depth = 0;
      for (long f : traces.getOrDefault(threadTraces.get(e.getKey()), new long[0])) {
        String frame = frames.getOrDefault(f, "?");
        if (depth++ < 6 || frame.startsWith("com/sairo") && !frame.contains("$$") && shown < 9) { if (frame.startsWith("com/sairo")) shown++; stack.append("\n          ").append(frame); }
      }
      reached += mark(roots, "스레드 " + name + stack, out);
    }
    out.forEach(System.out::print);
    System.out.printf("REACHED %.1fMB, 닿지 않는 것 %.1fMB%n", reached / 1048576.0, (all - reached) / 1048576.0);
  }
}
