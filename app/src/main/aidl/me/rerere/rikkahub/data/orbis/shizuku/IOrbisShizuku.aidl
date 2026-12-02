package me.rerere.rikkahub.data.orbis.shizuku;
import android.os.ParcelFileDescriptor;
interface IOrbisShizuku {
    void execute(String id, String command, in ParcelFileDescriptor output) = 0;
    void cancel(String id) = 1;
    int getUid() = 2;
    String readMiFitness(String fromDate, String throughDate) = 3;
    String readMiFitnessBound(String fromDate, String throughDate, String expectedBinding) = 4;
    void destroy() = 16777114;
}
