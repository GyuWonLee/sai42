import kr.dogfoot.hwp2hwpx.Hwp2Hwpx;
import kr.dogfoot.hwplib.object.HWPFile;
import kr.dogfoot.hwplib.reader.HWPReader;
import kr.dogfoot.hwpxlib.object.HWPXFile;
import kr.dogfoot.hwpxlib.writer.HWPXWriter;

/** sai42 HWP5 -> HWPX converter (hwplib + hwp2hwpx, Apache-2.0). Usage: input.hwp output.hwpx. Exit 0 ok, 20 read, 21 convert, 22 write. */
public final class Hwp2HwpxCli {
    public static void main(String[] args) {
        if (args.length != 2) { System.err.println("usage: input.hwp output.hwpx"); System.exit(2); }
        HWPFile in;
        try { in = HWPReader.fromFile(args[0]); } catch (Throwable e) { System.err.println("READ " + e.getClass().getName()); System.exit(20); return; }
        HWPXFile out;
        try { out = Hwp2Hwpx.toHWPX(in); } catch (Throwable e) { System.err.println("CONVERT " + e.getClass().getName()); System.exit(21); return; }
        try { HWPXWriter.toFilepath(out, args[1]); } catch (Throwable e) { System.err.println("WRITE " + e.getClass().getName()); System.exit(22); return; }
        System.exit(0);
    }
}
