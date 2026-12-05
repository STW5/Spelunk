package example.legacy;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.Socket;

public final class LegacyListener {
    private final QuoteCalculator quotes = new QuoteCalculator();

    public void readRequest(Socket socket) throws IOException {
        DataInputStream input = new DataInputStream(socket.getInputStream());
        int command = input.readUnsignedByte();
        int units = input.readUnsignedShort();
        int result = dispatch(command, units);
        DataOutputStream output = new DataOutputStream(socket.getOutputStream());
        output.writeInt(result);
        output.flush();
    }

    int dispatch(int command, int units) {
        if (command == 0x21) {
            return quotes.total(units);
        }
        return -9;
    }
}

final class QuoteCalculator {
    int total(int units) {
        if (units == 0) {
            return -1;
        }
        return units * 15;
    }
}
