import java.nio.file.*; import java.util.*; import org.graalvm.polyglot.*;
/** Operations et resultat d'extraits joues : fichier « nom ⇥ preparation ⇥ corps », \n = retour ligne. */
public class Dyn {
  static long T;
  public static void main(String[] a) throws Exception {
    String lang = a[0].endsWith("js.txt") ? "js" : "python"; List<String> out = new ArrayList<>();
    try (Engine e = Engine.newBuilder().option("engine.WarnInterpreterOnly", "false").allowExperimentalOptions(true).option("lw-statement-counter", "true").build()) {
      for (String l : Files.readAllLines(Path.of(a[0]))) { if (l.isBlank()) continue; String[] x = l.split("\t", -1); String r;
        try (Context c = Context.newBuilder(lang).engine(e).allowAllAccess(true).build()) {
          Value k = c.getPolyglotBindings().getMember("lwStatementCounter");
          if (lang.equals("python")) c.eval("python", "__import__('__graalpython__').lw_set_operations").execute(k);
          c.eval(lang, x[1].replace("\\n", "\n")); k.execute("reset");
          long debut = System.nanoTime(); try { Value v = c.eval(lang, x[2].replace("\\n", "\n")); long n = k.execute().asLong(); T = System.nanoTime() - debut; String s = v.toString().replace("\n", "\\n"); r = n + "\t" + (s.length() > 300 && System.getenv("LONG") == null ? s.length() + ":" + s.hashCode() : s); } catch (PolyglotException p) { T = System.nanoTime() - debut; r = k.execute().asLong() + "\tERR " + p.getMessage().replace("\n", " "); }
        } catch (Exception p) { r = "-1\tPREP " + p.getMessage(); }
        out.add(x[0] + "\t" + r); if (System.getenv("TEMPS") != null) System.out.println(x[0] + "\t" + r.substring(0, Math.min(90, r.length())) + "\t" + T / 1000000 + " ms"); } }
    Files.write(Path.of(a[1]), out); System.out.println(out.size() + " extraits");
  }
}
