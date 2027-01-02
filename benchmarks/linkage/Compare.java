import com.typesafe.tools.mima.core.MemberProblem;
import com.typesafe.tools.mima.core.MethodInfo;
import com.typesafe.tools.mima.lib.MiMaLib;
import dev.scpk.idea.LinkageProbe;
import java.io.File;
import java.nio.file.Path;
import scala.collection.immutable.List$;

/** Isolated probe for one requested library, selected replacement and concrete caller. */
public class Compare {
    public static void main(String[] args) throws Exception {
        var empty = List$.MODULE$;
        var mima = new MiMaLib(empty.empty(), MiMaLib.$lessinit$greater$default$2());
        var problems = mima.collectProblems(new File(args[0]), new File(args[1]), empty.empty());
        var caller = LinkageProbe.read(Path.of(args[2]), args[3]);
        var it = problems.iterator();
        while (it.hasNext()) {
            var problem = it.next();
            System.out.println("difference\t" + problem.description().apply("selected"));
            if (problem instanceof MemberProblem changed && changed.ref() instanceof MethodInfo method) {
                String owner = method.owner().fullName();
                String signature = method.bytecodeName() + method.descriptor().replace('.', '/');
                for (var call : LinkageProbe.references(caller, owner)) {
                    if (signature.equals(call.method())) {
                        System.out.println("reference\t" + args[3] + "." + call.caller() + " -> " + owner + "." + signature);
                    }
                }
            }
        }
    }
}
