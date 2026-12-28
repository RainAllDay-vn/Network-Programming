import java.awt.Dimension;
import java.awt.Frame;
import java.awt.GraphicsEnvironment;
import java.awt.Rectangle;
import java.lang.reflect.InvocationTargetException;
import java.util.Arrays;

/**
 * Demo launcher: runs the unmodified ServerMain / ClientMain with the GUI on the top half of the
 * screen and the terminal (wire log) on the bottom half.
 *
 * <p>It only places the two windows. The log is the program's own output, untouched.
 *
 * <p>Usage: DemoSplit server|client NAME full|left|right [program arguments...]
 * where full|left|right is the part of the bottom half used by the terminal.
 */
public final class DemoSplit {

    private static final double GUI_SHARE = 0.56;

    public static void main(String[] args) throws Exception {
        boolean server = args[0].equals("server");
        String name = args[1];
        String slot = args[2];
        String[] programArgs = Arrays.copyOfRange(args, 3, args.length);

        if (!GraphicsEnvironment.isHeadless()) {
            Rectangle area = GraphicsEnvironment.getLocalGraphicsEnvironment().getMaximumWindowBounds();
            int guiHeight = (int) (area.height * GUI_SHARE);
            if (System.console() != null) {
                int logWidth = slot.equals("full") ? area.width : area.width / 2;
                int logX = slot.equals("right") ? area.x + logWidth : area.x;
                // xterm window controls: move and resize the terminal (ignored where unsupported)
                System.out.printf("\u001b[3;%d;%dt\u001b[4;%d;%dt",
                        logX, area.y + guiHeight, area.height - guiHeight, logWidth);
                System.out.flush();
            }
            Thread placer = new Thread(() -> placeGui(
                    new Rectangle(area.x, area.y, area.width, guiHeight), name), "demo-window-placer");
            placer.setDaemon(true);
            placer.start();
        }

        String mainClass = server ? "com.fileshare.server.ServerMain" : "com.fileshare.client.ClientMain";
        try {
            Class.forName(mainClass).getMethod("main", String[].class).invoke(null, (Object) programArgs);
        } catch (InvocationTargetException e) {
            System.err.println("Không khởi động được: " + e.getCause());
            System.exit(1);
        }
    }

    private static void placeGui(Rectangle bounds, String name) {
        try {
            for (int i = 0; i < 150; i++) {
                for (Frame frame : Frame.getFrames()) {
                    if (frame.isShowing()) {
                        java.awt.EventQueue.invokeLater(() -> {
                            frame.setTitle(name.toUpperCase() + " | " + frame.getTitle());
                            frame.setMinimumSize(new Dimension(600, 300));
                            frame.setBounds(bounds);
                            frame.validate();
                        });
                        return;
                    }
                }
                Thread.sleep(100);
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }
}
