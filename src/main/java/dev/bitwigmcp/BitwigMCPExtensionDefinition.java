package dev.bitwigmcp;

import com.bitwig.extension.api.PlatformType;
import com.bitwig.extension.controller.AutoDetectionMidiPortNamesList;
import com.bitwig.extension.controller.ControllerExtension;
import com.bitwig.extension.controller.ControllerExtensionDefinition;
import com.bitwig.extension.controller.api.ControllerHost;

import java.util.UUID;

public final class BitwigMCPExtensionDefinition extends ControllerExtensionDefinition {
    private static final UUID EXTENSION_ID = UUID.fromString("d4f7a8c2-6b1e-4c9a-9f3a-2e5b7c1d8a40");

    @Override
    public String getName() {
        return "DrumsMCP Bridge";
    }

    @Override
    public String getAuthor() {
        return "DrumsMCP";
    }

    @Override
    public String getVersion() {
        return "1.5.0";
    }

    @Override
    public String getHardwareVendor() {
        return "DrumsMCP";
    }

    @Override
    public String getHardwareModel() {
        return "DrumsMCP Bridge";
    }

    @Override
    public int getNumMidiInPorts() {
        return 0;
    }

    @Override
    public int getNumMidiOutPorts() {
        return 0;
    }

    @Override
    public int getRequiredAPIVersion() {
        // 18 is what DrivenByMoss 25.0.1 targets for Bitwig 5.2.x; the real host API version is
        // reported at runtime by GET /ping (host.getHostApiVersion()).
        return 18;
    }

    @Override
    public UUID getId() {
        return EXTENSION_ID;
    }

    @Override
    public void listAutoDetectionMidiPortNames(AutoDetectionMidiPortNamesList list, PlatformType platformType) {
        // No MIDI ports: this extension talks to Bitwig via the Controller API only.
    }

    @Override
    public ControllerExtension createInstance(ControllerHost host) {
        return new BitwigMCPExtension(this, host);
    }
}
