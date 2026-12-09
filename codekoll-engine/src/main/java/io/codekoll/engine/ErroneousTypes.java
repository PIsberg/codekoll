package io.codekoll.engine;

import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.Tree;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.Trees;
import javax.lang.model.type.ArrayType;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;

/**
 * Finds a type javac could not resolve in a unit that reported no error of its own.
 *
 * <p>javac reports an unresolved name once, against the file that names it. A file that only
 * reaches it through another type's signature, such as a source-path file whose import is
 * missing, attributes without an error but with error types in its trees, and a rule run over
 * them sees calls it cannot resolve.
 */
final class ErroneousTypes {

  private ErroneousTypes() {}

  /** The first unresolved type in the unit, or {@code null} when every type resolved. */
  static String first(CompilationUnitTree unit, Trees trees) {
    String[] found = new String[1];
    new TreePathScanner<Void, Void>() {
      @Override
      public Void scan(Tree tree, Void unused) {
        if (tree == null || found[0] != null) {
          return null;
        }
        TypeMirror type = trees.getTypeMirror(new TreePath(getCurrentPath(), tree));
        TypeMirror error = error(type, 0);
        if (error != null) {
          found[0] = error.toString();
          return null;
        }
        return super.scan(tree, unused);
      }
    }.scan(new TreePath(unit), null);
    return found[0];
  }

  private static TypeMirror error(TypeMirror type, int depth) {
    if (type == null || depth > 8) {
      return null;
    }
    if (type.getKind() == TypeKind.ERROR) {
      return type;
    }
    if (type instanceof ArrayType array) {
      return error(array.getComponentType(), depth + 1);
    }
    if (type instanceof DeclaredType declared) {
      for (TypeMirror argument : declared.getTypeArguments()) {
        TypeMirror inner = error(argument, depth + 1);
        if (inner != null) {
          return inner;
        }
      }
    }
    return null;
  }
}
