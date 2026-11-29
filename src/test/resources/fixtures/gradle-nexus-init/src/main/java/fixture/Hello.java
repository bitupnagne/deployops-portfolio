package fixture;

public class Hello {
    public static String read(java.io.InputStream in) throws java.io.IOException {
        return org.apache.commons.io.IOUtils.toString(in, "UTF-8");
    }
}
