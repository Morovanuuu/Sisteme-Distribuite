package ro.ubm.sd.node;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.net.BindException;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import ro.ubm.sd.common.Discovery;
import ro.ubm.sd.common.Discovery.Member;
import ro.ubm.sd.common.Discovery.State;
import ro.ubm.sd.common.Protocol;

public class StorageNode {
    private final String id;
    private final Path dir;
    private final ExecutorService pool = Executors.newFixedThreadPool(16);
    private Discovery discovery;
    private Bully bully;

    private StorageNode(String id, Path dir) {
        this.id = id;
        this.dir = dir;
    }

    public static void main(String[] args) throws IOException {
        String id = "unknown";
        int port = 0;
        String dir = "";

        // Parsare argumente de tipul: --id n1 --port 7001 --dir data/n1
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--id":
                    id = args[++i];
                    break;
                case "--port":
                    port = Integer.parseInt(args[++i]);
                    break;
                case "--dir":
                    dir = args[++i];
                    break;
            }
        }

        // Verificăm dacă argumentele de bază au fost transmise
        if (id.equals("unknown") || port == 0 || dir.isEmpty()) {
            System.out.println("Eroare: Argumente incomplete. Rulați cu --id <ID> --port <PORT> --dir <DIR>");
            System.exit(1);
        }
        if (Bully.rank(id) < 0) {
            System.out.println("Eroare: ID-ul trebuie sa fie de forma n<numar> (ex. n1)");
            System.exit(1);
        }

        // Creare director dacă nu există
        File directory = new File(dir);
        if (!directory.exists()) {
            directory.mkdirs();
        }

        new StorageNode(id, Path.of(dir).toAbsolutePath().normalize()).run(port, dir);
    }

    private void run(int port, String dirName) throws IOException {
        try (ServerSocket server = new ServerSocket(port)) {
            log(String.format("pornit: port TCP %d, director %s", port, dirName));
            discovery = new Discovery(id, m -> {
                log(String.format("nod %s: %s (ultimul HELLO acum %d ms)",
                        m, m.state(), System.currentTimeMillis() - m.lastSeen()));
                bully.onMemberChange(m);
            });
            bully = new Bully(id, discovery.members(), this::log); // inainte de startListening: callback-ul il foloseste
            discovery.startListening();
            discovery.startAnnouncing(port);
            discovery.startMonitoring();
            bully.start();
            while (true) {
                Socket socket = server.accept();
                pool.submit(() -> handle(socket));
            }
        } catch (BindException e) {
            System.out.println("Eroare: portul " + port + " este deja utilizat");
            System.exit(1);
        }
    }

    // O conexiune transporta o singura cerere
    private void handle(Socket socket) {
        try (socket) {
            socket.setSoTimeout(30_000); // un client blocat nu tine ocupat un fir din pool la nesfarsit
            DataInputStream in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()));
            String[] h = Protocol.readHeader(in);
            try {
                if (h[0].equals("PUT") && h.length == 4) {
                    handlePut(h, in, out);
                } else if (h[0].equals("GET") && h.length == 2) {
                    handleGet(h, out);
                } else if (h[0].equals("GET_NODES") && h.length == 1) {
                    Protocol.writeHeader(out, nodesReply(id, bully.coordinator(), bully.epoch(), socket.getLocalAddress().getHostAddress(),
                            socket.getLocalPort(), discovery.members().values()));
                } else if (h[0].equals("ELECTION") && h.length == 3 && Bully.rank(h[1]) >= 0 && Bully.epochOf(h[2]) >= 0) {
                    Protocol.writeHeader(out, bully.onElection(h[1], Bully.epochOf(h[2])));
                } else if (h[0].equals("COORDINATOR") && h.length == 3 && Bully.rank(h[1]) >= 0 && Bully.epochOf(h[2]) >= 0) {
                    Protocol.writeHeader(out, bully.onCoordinator(h[1], Bully.epochOf(h[2])));
                } else {
                    Protocol.writeHeader(out, "ERROR antet invalid");
                }
            } catch (IllegalArgumentException e) { // dimensiune sau nume invalid primit de pe retea
                Protocol.writeHeader(out, "ERROR antet invalid");
            }
        } catch (IOException e) {
            log("conexiune esuata: " + e);
        }
    }

    // GET_NODES: raspunde doar coordonatorul, cu "NODES <coordonator> <mandat> id;ip;port;stare ..." sortat dupa rang;
    // ceilalti trimit clientul la el cu "NOT_COORDINATOR [id]"
    static String nodesReply(String selfId, String coordinator, long epoch, String selfAddress, int selfPort, Collection<Member> members) {
        if (!selfId.equals(coordinator)) {
            return coordinator == null ? "NOT_COORDINATOR" : "NOT_COORDINATOR " + coordinator;
        }
        Map<Integer, String> byRank = new TreeMap<>();
        byRank.put(Bully.rank(selfId), selfId + ";" + selfAddress + ";" + selfPort + ";" + State.ACTIV);
        for (Member m : members) {
            if (Bully.rank(m.id()) >= 0) { // ID-uri straine (ex. cu spatiu) ar strica antetul
                byRank.put(Bully.rank(m.id()), m.id() + ";" + m.address().getHostAddress() + ";" + m.port() + ";" + m.state());
            }
        }
        return "NODES " + selfId + " " + epoch + " " + String.join(" ", byRank.values());
    }

    // PUT <nume> <dimensiune> <sha256> + octeti
    private void handlePut(String[] h, DataInputStream in, DataOutputStream out) throws IOException {
        Path target = resolveInDir(h[1]);
        long size = Long.parseLong(h[2]);
        if (size < 0) {
            throw new IllegalArgumentException("dimensiune negativa");
        }
        // UUID: doua incarcari simultane cu acelasi nume nu scriu in acelasi .part
        Path tmp = dir.resolve(h[1] + "." + UUID.randomUUID() + ".part");
        try {
            String actual = Protocol.receiveBytes(in, size, tmp);
            if (!actual.equals(h[3])) {
                Protocol.writeHeader(out, "ERROR checksum diferit");
                return;
            }
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            log("stocat: " + h[1] + " (" + size + " octeti)");
            Protocol.writeHeader(out, "STORED " + actual);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    // GET <nume>
    private void handleGet(String[] h, DataOutputStream out) throws IOException {
        Path file = resolveInDir(h[1]);
        if (!Files.isRegularFile(file)) {
            Protocol.writeHeader(out, "NOT_FOUND");
            return;
        }
        Protocol.writeHeader(out, "FILE " + Files.size(file) + " " + Protocol.checksum(file));
        Files.copy(file, out);
        out.flush();
    }

    // Numele vine de pe retea: "../x" sau o cale absoluta nu au voie sa iasa din directorul nodului
    private Path resolveInDir(String name) {
        Path path = dir.resolve(name).normalize();
        if (!dir.equals(path.getParent())) {
            throw new IllegalArgumentException("nume invalid: " + name);
        }
        return path;
    }

    private void log(String message) {
        System.out.println(LocalTime.now().truncatedTo(ChronoUnit.MILLIS) + " [" + id + "] " + message);
    }
}
