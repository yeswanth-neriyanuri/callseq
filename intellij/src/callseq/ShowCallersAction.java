package callseq;

/** Opens the diagram of every path that leads to the method. */
public final class ShowCallersAction extends ShowSequenceAction {
  @Override boolean callers() {
    return true;
  }
}
