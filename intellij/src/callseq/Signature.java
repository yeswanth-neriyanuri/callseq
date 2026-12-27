package callseq;

import com.intellij.openapi.util.text.StringUtil;
import com.intellij.psi.*;
import com.intellij.psi.javadoc.PsiDocComment;
import java.util.Arrays;
import java.util.stream.Collectors;

/** Describes a method to someone who has not opened its code. */
final class Signature {
  private static final int MAX_ARGUMENT = 24;
  private static final int MAX_ARGUMENTS = 60;

  private Signature() {}

  /** What a call passes, as written there, or the parameter names if it is not called by name. */
  static String arguments(PsiElement site, PsiParameterListOwner target, boolean named) {
    var list = (named && site instanceof PsiCall call) ? call.getArgumentList() : null;
    var written = (named && Kotlin.is(site)) ? Kotlin.arguments(site) : null;
    var parts = (written != null) ? written : (list != null)
        ? Arrays.stream(list.getExpressions()).map(Signature::shorten).toList()
        : Arrays.stream(target.getParameterList().getParameters()).map(PsiParameter::getName).toList();
    var text = String.join(", ", parts);
    return (text.length() <= MAX_ARGUMENTS) ? text : text.substring(0, MAX_ARGUMENTS) + "…";
  }

  private static String shorten(PsiExpression argument) {
    if (argument instanceof PsiLambdaExpression) return "lambda";
    var text = argument.getText().replaceAll("\\s+", " ");
    return (text.length() <= MAX_ARGUMENT) ? text : text.substring(0, MAX_ARGUMENT) + "…";
  }

  /** The parameter and return types, then what the Javadoc starts with, as HTML. */
  static String describe(PsiElement element) {
    if (Kotlin.is(element)) return escape(Kotlin.header(element));
    if (!(element instanceof PsiMethod method)) return "";
    var text = new StringBuilder("(").append(Arrays.stream(method.getParameterList().getParameters())
        .map(p -> escape(p.getType().getPresentableText()) + " " + p.getName())
        .collect(Collectors.joining(", "))).append(')');
    if (method.getReturnType() != null) {
      text.append(": ").append(escape(method.getReturnType().getPresentableText()));
    }
    var summary = summary(method);
    if (!summary.isEmpty()) text.append("<br>").append(escape(summary));
    return text.toString();
  }

  private static String summary(PsiMethod method) {
    var comment = comment(method);
    if (comment == null) return "";
    var text = Arrays.stream(comment.getDescriptionElements()).map(PsiElement::getText)
        .collect(Collectors.joining())
        .replaceAll("\\{@\\w+\\s+([^}]*)}", "$1").replaceAll("<[^>]*>", "")
        .replaceAll("\\s+", " ").strip();
    text = StringUtil.unescapeXmlEntities(text);
    int end = text.indexOf(". ");
    return (end < 0) ? text : text.substring(0, end + 1);
  }

  private static PsiDocComment comment(PsiMethod method) {
    if (method.getDocComment() != null) return method.getDocComment();
    for (var overridden : method.findSuperMethods()) {
      var source = (overridden.getNavigationElement() instanceof PsiMethod m) ? m : overridden;
      if (source.getDocComment() != null) return source.getDocComment();
    }
    return null;
  }

  private static String escape(String text) {
    return StringUtil.escapeXmlEntities(text);
  }
}
