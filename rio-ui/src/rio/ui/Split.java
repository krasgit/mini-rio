package rio.ui;

/**
 * A two-child Box with explicit flex weights. The client renders it the
 * same way as a box, but the distinct type lets a future draggable
 * splitter be added without changing the wire format.
 */
public class Split extends Box {

    public Split(String direction, Widget first, Widget second) {
        this(direction, first, 1, second, 1);
    }

    public Split(String direction, Widget first, int firstGrow, Widget second, int secondGrow) {
        super(direction);
        add(first, firstGrow);
        add(second, secondGrow);
    }

    @Override
    protected String typeName() { return "split"; }
}
