import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class TupleTest {
  @Test
  public void readsScalaTuple() {
    var tuple = new scala.Tuple2<>("java", "scala");
    assertEquals("scala", tuple._2());
  }
}
