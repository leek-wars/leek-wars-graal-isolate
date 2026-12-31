import java.lang.reflect.*; import java.nio.file.*; import java.util.*;
import org.graalvm.polyglot.*;
/** Cout en operations que le compilateur Python a pose dans chaque fonction de chaque fichier. */
public class Cout {
  static Object receiver(Value v) throws Exception { for (Class<?> c = v.getClass(); c != null; c = c.getSuperclass()) for (Field f : c.getDeclaredFields()) if (f.getName().equals("receiver")) { f.setAccessible(true); return f.get(v);} throw new Error("receiver"); }
  static Method m(Class<?> c, String n, Class<?>... p) throws Exception { for (; c != null; c = c.getSuperclass()) try { Method x = c.getDeclaredMethod(n, p); x.setAccessible(true); return x; } catch (NoSuchMethodException e) {} throw new Error(n); }
  static Value codes;
  static void walk(String file, Value code, Set<Object> seen, List<String> out) throws Exception {
    Object pcode = receiver(code);
    Object target = m(pcode.getClass(), "getRootCallTarget").invoke(pcode);
    Object root = m(target.getClass(), "getRootNode").invoke(target);
    Object bytecode = m(root.getClass(), "getBytecodeNode").invoke(root);
    long sum = 0, resume = 0; int blocs = 0; List<Integer> couts = new ArrayList<>();
    for (Object ins : (Iterable<?>) m(bytecode.getClass(), "getInstructions").invoke(bytecode)) {
      String name = (String) m(ins.getClass(), "getName").invoke(ins);
      if (!name.contains("LwCount")) continue;
      for (Object arg : (Iterable<?>) m(ins.getClass(), "getArguments").invoke(ins)) {
        String kind = m(arg.getClass(), "getKind").invoke(arg).toString();
        if (kind.equals("CONSTANT")) { Object c = m(arg.getClass(), "asConstant").invoke(arg); if (c instanceof int[] a) { sum += a[0]; blocs++; couts.add(a[0]); } else if (c instanceof Integer i) { resume += i; couts.add(-i); } }
        else if (kind.equals("INTEGER")) { int i = (Integer) m(arg.getClass(), "asInteger").invoke(arg); resume += i; couts.add(-i); }
      }
    }
    Collections.sort(couts);
    out.add(file + "\t" + code.getMember("co_qualname").asString() + ":" + code.getMember("co_firstlineno").asInt() + "\t" + sum + "\t" + resume + "\t" + (System.getenv("DETAIL") != null ? couts : ""));
    Value subs = codes.execute(code);
    for (long i = 0; i < subs.getArraySize(); i++) walk(file, subs.getArrayElement(i), seen, out);
  }
  public static void main(String[] a) throws Exception {
    List<String> out = new ArrayList<>(); int echecs = 0;
    try (Engine e = Engine.newBuilder("python").option("engine.WarnInterpreterOnly", "false").build(); Context c = Context.newBuilder("python").engine(e).allowAllAccess(true).build()) {
      c.eval("python", "import types\ndef lw_subs(c):\n    return [x for x in c.co_consts if isinstance(x, types.CodeType)]\ndef lw_compile(s, f):\n    return compile(s, f, 'exec', dont_inherit=True)\n");
      codes = c.getBindings("python").getMember("lw_subs"); Value compile = c.getBindings("python").getMember("lw_compile");
      for (String f : Files.readAllLines(Path.of(a[0]))) {
        String s; try { s = Files.readString(Path.of(f)); } catch (Exception x) { continue; }
        try { walk(f, compile.execute(s, f), new HashSet<>(), out); } catch (PolyglotException x) { echecs++; out.add(f + "\tECHEC " + x.getMessage()); }
      }
    }
    Files.write(Path.of(a[1]), out); System.out.println(out.size() + " fonctions, " + echecs + " fichiers en echec");
  }
}
