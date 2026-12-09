package io.codekoll.rules.deadcode;

import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.Element;
import javax.lang.model.element.TypeElement;

/** Detects {@code @SuppressWarnings("unused")} on an element or any enclosing element. */
final class UnusedSuppression {

  private UnusedSuppression() {}

  static boolean covers(Element element) {
    for (Element e = element; e != null; e = e.getEnclosingElement()) {
      for (AnnotationMirror a : e.getAnnotationMirrors()) {
        if (a.getAnnotationType().asElement() instanceof TypeElement t
            && t.getQualifiedName().contentEquals("java.lang.SuppressWarnings")
            && a.getElementValues().values().stream()
                .anyMatch(v -> v.toString().contains("\"unused\""))) {
          return true;
        }
      }
    }
    return false;
  }
}
