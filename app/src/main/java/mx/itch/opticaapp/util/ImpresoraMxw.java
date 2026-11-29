package mx.itch.opticaapp.util;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothStatusCodes;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.os.Build;
import android.os.ParcelUuid;
import android.os.SystemClock;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/** Impresión BLE de tickets para MXW-W5. Llamar desde un hilo de trabajo con permisos vigentes. */
@SuppressLint("MissingPermission")
public final class ImpresoraMxw {
    public static final String MODELO = "MXW-W5";
    private static final int FABRICANTE_MXW = 0x0F48;
    private static final int BYTES_POR_FILA = TicketPdf.ANCHO_TERMICO / 8;
    private static final int CONSULTAR = 0xA1;
    private static final int INTENSIDAD = 0xA2;
    private static final int VERSION = 0xB1;
    private static final int INICIAR = 0xA9;
    private static final int COMPLETADO = 0xAA;
    private static final int FINALIZAR = 0xAD;
    private static final UUID SERVICIO = uuid("ae30");
    private static final UUID SERVICIO_ALTERNO = uuid("af30");
    private static final UUID CONTROL = uuid("ae01");
    private static final UUID ESTADO = uuid("ae02");
    private static final UUID DATOS = uuid("ae03");
    private static final UUID CONFIG_NOTIFICACIONES = uuid("2902");

    private ImpresoraMxw() {
    }

    public static String[] permisos() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                ? new String[]{Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT}
                : new String[]{Manifest.permission.ACCESS_FINE_LOCATION};
    }

    private static BluetoothAdapter adaptadorActivo(Context context) throws IOException {
        BluetoothManager manager = context.getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
        if (adapter == null) throw new IOException("Este teléfono no tiene Bluetooth.");
        if (!adapter.isEnabled()) throw new IOException("Activa Bluetooth y vuelve a intentar.");
        return adapter;
    }

    public static BluetoothDevice porDireccion(Context context, String entrada) throws IOException {
        String direccion = entrada.trim().toUpperCase(Locale.ROOT);
        if (!BluetoothAdapter.checkBluetoothAddress(direccion)) {
            throw new IllegalArgumentException("Escribe una dirección de seis pares separados por dos puntos.");
        }
        return adaptadorActivo(context).getRemoteDevice(direccion);
    }

    private static boolean esMxw(ScanResult resultado) {
        if (!resultado.isConnectable()) return false;
        ScanRecord anuncio = resultado.getScanRecord();
        String nombre = anuncio == null ? null : anuncio.getDeviceName();
        if (MODELO.equalsIgnoreCase(nombre == null ? null : nombre.trim())) return true;
        if (nombre != null && !nombre.isEmpty()) return false;
        if (anuncio == null || anuncio.getManufacturerSpecificData(FABRICANTE_MXW) == null) return false;
        List<ParcelUuid> servicios = anuncio.getServiceUuids();
        return servicios != null && (servicios.contains(new ParcelUuid(SERVICIO_ALTERNO))
                || servicios.contains(new ParcelUuid(SERVICIO)));
    }

    public static List<BluetoothDevice> buscar(Context context) throws IOException, InterruptedException {
        BluetoothLeScanner scanner = adaptadorActivo(context).getBluetoothLeScanner();
        if (scanner == null) throw new IOException("Bluetooth LE no está disponible.");

        Map<String, BluetoothDevice> dispositivos = new LinkedHashMap<>();
        CountDownLatch fallo = new CountDownLatch(1);
        ScanCallback callback = new ScanCallback() {
            @Override
            public void onScanResult(int tipo, ScanResult resultado) {
                if (!esMxw(resultado)) return;
                BluetoothDevice dispositivo = resultado.getDevice();
                synchronized (dispositivos) {
                    dispositivos.put(dispositivo.getAddress(), dispositivo);
                }
            }

            @Override
            public void onScanFailed(int codigo) {
                fallo.countDown();
            }
        };
        ScanSettings ajustes = new ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build();
        // La MXW-W5 puede anunciar AF30 aunque el servicio GATT de impresión sea AE30.
        scanner.startScan(Collections.emptyList(), ajustes, callback);
        try {
            if (fallo.await(8, TimeUnit.SECONDS)) throw new IOException("No se pudo buscar la impresora.");
        } finally {
            scanner.stopScan(callback);
        }

        synchronized (dispositivos) {
            return new ArrayList<>(dispositivos.values());
        }
    }

    /** Devuelve true solo si la impresora confirmó que terminó. */
    public static boolean imprimir(Context context, BluetoothDevice dispositivo, TicketPdf.Diseno ticket)
            throws IOException, InterruptedException {
        byte[] pixeles = ticket.rasterizar();
        try (Conexion conexion = new Conexion(context, dispositivo)) {
            return conexion.enviar(pixeles);
        }
    }

    private static UUID uuid(String corto) {
        return UUID.fromString("0000" + corto + "-0000-1000-8000-00805f9b34fb");
    }

    private static byte[] comando(int codigo, byte... carga) {
        byte[] datos = new byte[8 + carga.length];
        datos[0] = 0x22;
        datos[1] = 0x21;
        datos[2] = (byte) codigo;
        datos[4] = (byte) carga.length;
        datos[5] = (byte) (carga.length >> 8);
        System.arraycopy(carga, 0, datos, 6, carga.length);
        int crc = 0;
        for (byte b : carga) {
            crc ^= b & 0xFF;
            for (int bit = 0; bit < 8; bit++) {
                crc = ((crc << 1) ^ ((crc & 0x80) == 0 ? 0 : 0x07)) & 0xFF;
            }
        }
        datos[6 + carga.length] = (byte) crc;
        datos[7 + carga.length] = (byte) 0xFF;
        return datos;
    }

    private static byte[] comandoImpresion(int codigo, byte... carga) {
        byte[] datos = comando(codigo, carga);
        // Las órdenes V5X de inicio y cierre llevan dos ceros tras la carga.
        datos[datos.length - 2] = 0;
        datos[datos.length - 1] = 0;
        return datos;
    }

    private static byte[] cargaRespuesta(byte[] paquete, int codigo) {
        if (paquete.length < 6 || paquete[0] != 0x22 || paquete[1] != 0x21
                || (paquete[2] & 0xFF) != codigo) return null;
        // Algunas MXW responden con un sufijo compacto de 00. La longitud
        // de la cabecera delimita la carga de la notificación GATT.
        int largo = (paquete[4] & 0xFF) | ((paquete[5] & 0xFF) << 8);
        if (largo > paquete.length - 6) return null;
        return Arrays.copyOfRange(paquete, 6, 6 + largo);
    }

    private static final class Conexion extends BluetoothGattCallback implements AutoCloseable {
        private static final byte[] DESCONECTADO = new byte[0];
        private final BlockingQueue<Integer> operaciones = new LinkedBlockingQueue<>();
        private final BlockingQueue<byte[]> notificaciones = new LinkedBlockingQueue<>();
        private final CountDownLatch mtuListo = new CountDownLatch(1);
        private final BluetoothGatt gatt;
        private volatile int mtu = 23;
        private volatile boolean desconectada;

        Conexion(Context context, BluetoothDevice dispositivo) throws IOException {
            gatt = dispositivo.connectGatt(context, false, this, BluetoothDevice.TRANSPORT_LE);
            if (gatt == null) throw new IOException("No se pudo iniciar la conexión Bluetooth.");
        }

        @Override
        public void onConnectionStateChange(BluetoothGatt g, int estado, int conexion) {
            if (estado == BluetoothGatt.GATT_SUCCESS && conexion == BluetoothProfile.STATE_CONNECTED) {
                operaciones.offer(estado);
            } else if (conexion == BluetoothProfile.STATE_DISCONNECTED || estado != BluetoothGatt.GATT_SUCCESS) {
                desconectada = true;
                mtuListo.countDown();
                operaciones.offer(-1);
                notificaciones.offer(DESCONECTADO);
            }
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt g, int estado) {
            operaciones.offer(estado);
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int estado) {
            operaciones.offer(estado);
        }

        @Override
        public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int estado) {
            operaciones.offer(estado);
        }

        @Override
        public void onMtuChanged(BluetoothGatt g, int negociado, int estado) {
            if (estado == BluetoothGatt.GATT_SUCCESS) mtu = negociado;
            mtuListo.countDown();
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] valor) {
            if (ESTADO.equals(c.getUuid()) && valor.length > 0) notificaciones.offer(valor.clone());
        }

        @Override
        @SuppressWarnings("deprecation")
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU && c.getValue() != null) {
                onCharacteristicChanged(g, c, c.getValue());
            }
        }

        boolean enviar(byte[] pixeles) throws IOException, InterruptedException {
            esperarOperacion(12, "conectar con MXW-W5");
            if (!gatt.discoverServices()) throw new IOException("No se pudo detectar el servicio de impresión.");
            esperarOperacion(8, "detectar el servicio de impresión");
            BluetoothGattService servicio = gatt.getService(SERVICIO);
            if (servicio == null) servicio = gatt.getService(SERVICIO_ALTERNO);
            if (servicio == null) throw new IOException("MXW-W5 no expone el servicio de impresión esperado.");
            BluetoothGattCharacteristic control = caracteristica(servicio, CONTROL,
                    BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE);
            BluetoothGattCharacteristic datos = caracteristica(servicio, DATOS,
                    BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE);
            BluetoothGattCharacteristic estado = caracteristica(servicio, ESTADO,
                    BluetoothGattCharacteristic.PROPERTY_NOTIFY);
            activar(estado);
            if (gatt.requestMtu(185)) mtuListo.await(5, TimeUnit.SECONDS);
            escribir(control, comando(VERSION, (byte) 0));
            esperarRespuesta(VERSION, 1);
            escribir(control, comando(CONSULTAR, (byte) 0));
            byte[] respuesta = esperarRespuesta(CONSULTAR, 2);
            if (respuesta != null && respuesta.length > 12 && respuesta[12] != 0) {
                throw new IOException("Revisa el papel, la tapa y la batería de la impresora.");
            }
            // Si el firmware no responde a la consulta, A9 aún debe aceptar el trabajo.
            escribir(control, comando(INTENSIDAD, (byte) 0x5D));
            Thread.sleep(100);
            int alto = pixeles.length / BYTES_POR_FILA;
            escribir(control, comandoImpresion(INICIAR, (byte) alto, (byte) (alto >>> 8),
                    (byte) 0x30, (byte) 0));
            byte[] inicio = esperarRespuesta(INICIAR, 8);
            if (inicio == null || inicio.length == 0) {
                throw new IOException("La MXW-W5 no confirmó el inicio de impresión (A9).");
            }
            if (inicio[0] != 0) {
                throw new IOException("La MXW-W5 rechazó el ticket (código " + (inicio[0] & 0xFF)
                        + "). Revisa el papel y que no esté imprimiendo.");
            }
            int bloque = Math.max(20, Math.min(180, mtu - 3));
            for (int i = 0; i < pixeles.length; i += bloque) {
                escribir(datos, Arrays.copyOfRange(pixeles, i, Math.min(i + bloque, pixeles.length)));
                Thread.sleep(20);
            }
            try {
                escribir(control, comandoImpresion(FINALIZAR, (byte) 0));
                return esperarRespuesta(COMPLETADO, 30) != null;
            } catch (IOException e) {
                return false;
            }
        }

        private BluetoothGattCharacteristic caracteristica(BluetoothGattService servicio, UUID id, int propiedad)
                throws IOException {
            BluetoothGattCharacteristic c = servicio.getCharacteristic(id);
            if (c == null || (c.getProperties() & propiedad) == 0) {
                throw new IOException("La impresora no tiene los canales de impresión compatibles.");
            }
            return c;
        }

        @SuppressWarnings("deprecation")
        private void activar(BluetoothGattCharacteristic estado) throws IOException, InterruptedException {
            BluetoothGattDescriptor descriptor = estado.getDescriptor(CONFIG_NOTIFICACIONES);
            if (descriptor == null || !gatt.setCharacteristicNotification(estado, true)) {
                throw new IOException("No se pudo escuchar la respuesta de la impresora.");
            }
            byte[] valor = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE;
            boolean iniciado;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                iniciado = gatt.writeDescriptor(descriptor, valor) == BluetoothStatusCodes.SUCCESS;
            } else {
                iniciado = descriptor.setValue(valor) && gatt.writeDescriptor(descriptor);
            }
            if (!iniciado) throw new IOException("No se pudieron activar las notificaciones de la impresora.");
            esperarOperacion(5, "activar notificaciones");
        }

        @SuppressWarnings("deprecation")
        private void escribir(BluetoothGattCharacteristic c, byte[] datos) throws IOException, InterruptedException {
            if (Thread.interrupted()) throw new InterruptedException();
            if (desconectada) throw new IOException("La impresora se desconectó.");
            int tipo = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE;
            boolean iniciado;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                iniciado = gatt.writeCharacteristic(c, datos, tipo) == BluetoothStatusCodes.SUCCESS;
            } else {
                c.setWriteType(tipo);
                iniciado = c.setValue(datos) && gatt.writeCharacteristic(c);
            }
            if (!iniciado) throw new IOException("Se interrumpió el envío del ticket.");
            esperarOperacion(5, "enviar datos a MXW-W5");
        }

        private void esperarOperacion(int segundos, String accion) throws IOException, InterruptedException {
            Integer resultado = operaciones.poll(segundos, TimeUnit.SECONDS);
            if (desconectada || resultado == null || resultado != BluetoothGatt.GATT_SUCCESS) {
                throw new IOException("No se pudo " + accion + ".");
            }
        }

        private byte[] esperarRespuesta(int codigo, int segundos) throws IOException, InterruptedException {
            long limite = SystemClock.elapsedRealtime() + TimeUnit.SECONDS.toMillis(segundos);
            long espera;
            while ((espera = limite - SystemClock.elapsedRealtime()) > 0) {
                byte[] paquete = notificaciones.poll(espera, TimeUnit.MILLISECONDS);
                if (paquete == null) break;
                if (paquete == DESCONECTADO) throw new IOException("La impresora se desconectó.");
                byte[] carga = cargaRespuesta(paquete, codigo);
                if (carga != null) return carga;
            }
            return null;
        }

        @Override
        public void close() {
            try {
                gatt.disconnect();
            } finally {
                gatt.close();
            }
        }
    }
}

