package android.content.res;

import java.io.IOException;
import java.io.InputStream;

// The class of the Android test stubs cannot be created. This one has no assets.
public class AssetManager {
    public InputStream open(String fileName) throws IOException {
        throw new IOException(fileName);
    }
}
