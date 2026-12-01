package mx.itch.opticaapp.ui.venta;

import android.Manifest;
import android.bluetooth.BluetoothDevice;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;
import androidx.core.os.BundleCompat;
import androidx.fragment.app.Fragment;
import androidx.navigation.fragment.NavHostFragment;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Consumer;

import mx.itch.opticaapp.R;
import mx.itch.opticaapp.data.Preferencias;
import mx.itch.opticaapp.data.Seguimientos;
import mx.itch.opticaapp.data.Sesion;
import mx.itch.opticaapp.databinding.FragmentVentaRegistradaBinding;
import mx.itch.opticaapp.model.Documento;
import mx.itch.opticaapp.model.Venta;
import mx.itch.opticaapp.util.Animaciones;
import mx.itch.opticaapp.util.Aviso;
import mx.itch.opticaapp.util.Documentos;
import mx.itch.opticaapp.util.Formato;
import mx.itch.opticaapp.util.HojaOpciones;
import mx.itch.opticaapp.util.Impresion;
import mx.itch.opticaapp.util.ImpresoraMxw;
import mx.itch.opticaapp.util.Pdf;
import mx.itch.opticaapp.util.TicketPdf;

/**
 * Se abre al cobrar: muestra el ticket tal como lo verá el cliente y permite mandarlo por
 * WhatsApp, imprimirlo (58 mm o cualquier impresora), guardarlo como PDF o empezar otra venta.
 * Si la venta tiene seguimiento, se puede compartir su enlace desde las opciones.
 */
public class VentaRegistradaFragment extends Fragment {

    public static final String ARG_VENTA = "venta";
    /** Teléfono del paciente (para abrir su chat de WhatsApp); vacío en "Público general". */
    public static final String ARG_TELEFONO = "telefono";
    /** Se marca al registrar el ticket en documentos, para no repetirlo si se gira la pantalla. */
    private static final String ARG_REGISTRADO = "registrado";

    private static final Locale MX = Locale.forLanguageTag("es-MX");

    private static final ExecutorService HILO_IMPRESION = Executors.newSingleThreadExecutor();
    private final Handler principal = new Handler(Looper.getMainLooper());
    private Future<?> trabajoImpresora;

    private FragmentVentaRegistradaBinding binding;
    private Venta venta;
    private String telefono;
    @Nullable
    private TicketPdf.Archivo ticket;
    private TicketPdf.Diseno disenoTicket;

    /** "Guardar PDF": Android pregunta dónde (Descargas, Drive...) sin pedir permisos. */
    private final ActivityResultLauncher<String> guardar = registerForActivityResult(
            new ActivityResultContracts.CreateDocument("application/pdf"), this::guardarEn);

    private final ActivityResultLauncher<String[]> permisosImpresora = registerForActivityResult(
            new ActivityResultContracts.RequestMultiplePermissions(), resultado -> {
                if (binding == null) return;
                if (tienePermisosImpresora()) buscarImpresoras();
                else mensaje("Para imprimir por Bluetooth, concede el permiso que solicita Android.");
            });

    private final ActivityResultLauncher<String> permisoConexionImpresora = registerForActivityResult(
            new ActivityResultContracts.RequestPermission(), concedido -> {
                if (binding == null) return;
                if (concedido) mostrarDireccionImpresora();
                else mensaje("Concede el permiso de dispositivos cercanos para conectar la impresora.");
            });

    private final ActivityResultLauncher<String> permisoImpresoraGuardada = registerForActivityResult(
            new ActivityResultContracts.RequestPermission(), concedido -> {
                if (binding == null) return;
                if (concedido) imprimirConMxwGuardada();
                else mensaje("Concede el permiso de dispositivos cercanos para conectar la impresora.");
            });

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        binding = FragmentVentaRegistradaBinding.inflate(inflater, container, false);
        return binding.getRoot();
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        Bundle args = getArguments();
        venta = args != null ? BundleCompat.getSerializable(args, ARG_VENTA, Venta.class) : null;
        telefono = args != null ? args.getString(ARG_TELEFONO, "") : "";
        if (venta == null || !Sesion.estaActiva()) {
            NavHostFragment.findNavController(this).popBackStack();
            return;
        }

        float densidad = getResources().getDisplayMetrics().density;
        binding.ticket.setBackground(new PapelTicket(Color.WHITE, 0x33141228, densidad));
        binding.tvSubtitulo.setText("Folio " + texto(venta.folio) + " · " + fechaLarga(venta));
        disenoTicket = new TicketPdf.Diseno(requireContext(), Sesion.getOptica(), venta);
        binding.ticket.mostrar(disenoTicket);

        binding.btnWhatsApp.setOnClickListener(v -> enviarPorWhatsApp());
        binding.btnImprimir.setOnClickListener(v -> imprimir());
        binding.btnGuardar.setOnClickListener(v -> guardar.launch(nombreArchivo()));
        binding.btnNuevaVenta.setOnClickListener(v -> NavHostFragment.findNavController(this).popBackStack());
        binding.btnMas.setOnClickListener(v -> masOpciones());

        if (Animaciones.entrada(this, binding.encabezado, binding.ticket)) {
            Animaciones.subir(binding.pie, 40 * densidad, 260);
        }
    }

    /** "23 nov 2026, 11:40" */
    private static String fechaLarga(Venta v) {
        if (v.fecha == null) return "";
        return new SimpleDateFormat("d MMM yyyy, HH:mm", MX).format(v.fecha).replace(".", "");
    }

    // ---------------- Acciones ----------------

    /** Genera el PDF la primera vez (o si Android limpió la caché) y lo deja registrado en Firebase. */
    @Nullable
    private TicketPdf.Archivo ticket() {
        if (ticket != null && ticket.pdf.exists()) return ticket;
        try {
            ticket = TicketPdf.crear(requireContext(), disenoTicket);
        } catch (IOException e) {
            mensaje("No se pudo crear el ticket: " + e.getMessage());
            return null;
        }
        Bundle args = getArguments();
        if (args != null && !args.getBoolean(ARG_REGISTRADO, false)) {
            Documentos.registrar(ticket.pdf, Documento.TICKET, "Ticket " + texto(venta.folio) + " · "
                    + Formato.moneda(venta.total), venta.id, venta.pacienteNombre);
            args.putBoolean(ARG_REGISTRADO, true);
        }
        return ticket;
    }

    private String nombreArchivo() {
        return "Ticket " + texto(venta.folio) + ".pdf";
    }

    /**
     * Abre WhatsApp (o WhatsApp Business) con el PDF y un mensaje. Si el paciente tiene teléfono,
     * se intenta abrir directo su chat; si no está en los contactos del teléfono, WhatsApp pide
     * elegir a quién mandarlo. Sin WhatsApp instalado se abre el menú normal de compartir.
     */
    private void enviarPorWhatsApp() {
        TicketPdf.Archivo t = ticket();
        if (t == null) return;
        Context ctx = requireContext();
        Uri uri = FileProvider.getUriForFile(ctx, ctx.getPackageName() + ".fileprovider", t.pdf);
        Intent envio = new Intent(Intent.ACTION_SEND);
        envio.setType("application/pdf");
        envio.putExtra(Intent.EXTRA_STREAM, uri);
        envio.putExtra(Intent.EXTRA_TEXT, mensajeParaCliente());
        envio.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        String numero = numeroWhatsApp(telefono);
        if (!numero.isEmpty()) envio.putExtra("jid", numero + "@s.whatsapp.net");

        for (String paquete : new String[]{"com.whatsapp", "com.whatsapp.w4b"}) {
            envio.setPackage(paquete);
            try {
                startActivity(envio);
                return;
            } catch (ActivityNotFoundException noEsta) {
                // se prueba con el siguiente
            }
        }
        envio.setPackage(null);
        envio.removeExtra("jid");
        startActivity(Intent.createChooser(envio, "Enviar ticket"));
    }

    /** 10 dígitos de México → con lada internacional 52. Vacío si no parece un número válido. */
    private static String numeroWhatsApp(@Nullable String telefono) {
        if (telefono == null) return "";
        String d = telefono.replaceAll("[^0-9]", "");
        if (d.length() == 10) return "52" + d;
        if (d.length() == 12 && d.startsWith("52")) return d;
        return "";
    }

    private String mensajeParaCliente() {
        String nombre = texto(venta.pacienteNombre);
        String saludo = venta.pacienteId == null || venta.pacienteId.isEmpty() || nombre.isEmpty()
                ? "Hola" : "Hola " + nombre.split("\\s+")[0];
        StringBuilder m = new StringBuilder(saludo).append(", gracias por tu compra en ")
                .append(texto(Sesion.getOptica().nombre)).append(". Te mando tu ticket ")
                .append(texto(venta.folio)).append('.');
        if (venta.tieneSeguimiento()) {
            m.append("\n\nAquí puedes ver cómo va tu pedido: ").append(Seguimientos.url(venta.seguimiento));
        }
        return m.toString();
    }

    private void imprimir() {
        Context contexto = requireContext();
        boolean guardada = !Preferencias.getImpresoraMxw(contexto).isEmpty();
        HojaOpciones hoja = HojaOpciones.con(contexto, "Imprimir ticket");
        if (guardada) {
            hoja.opcion(R.drawable.ic_imprimir, "Imprimir en mi MXW-W5",
                    "Conectar a la impresora guardada", this::imprimirConMxwGuardada);
        }
        hoja.opcion(R.drawable.ic_imprimir, guardada ? "Buscar otra MXW-W5" : "MXW-W5 por Bluetooth",
                        "Buscar impresoras cercanas", this::imprimirMxw)
                .opcion(R.drawable.ic_imprimir, "Conectar MXW-W5 por dirección",
                        "Introduce la dirección Bluetooth que aparece en nRF Connect", this::pedirDireccionImpresora)
                .opcion(R.drawable.ic_imprimir, "Impresión de Android",
                        "Otras impresoras y Guardar como PDF", this::imprimirConAndroid)
                .mostrar();
    }

    private boolean tienePermisosImpresora() {
        for (String permiso : ImpresoraMxw.permisos()) {
            if (ContextCompat.checkSelfPermission(requireContext(), permiso)
                    != PackageManager.PERMISSION_GRANTED) return false;
        }
        return true;
    }

    private void imprimirMxw() {
        if (binding == null || trabajoImpresora != null) return;
        if (tienePermisosImpresora()) buscarImpresoras();
        else permisosImpresora.launch(ImpresoraMxw.permisos());
    }

    private void buscarImpresoras() {
        if (binding == null || trabajoImpresora != null) return;
        Context app = requireContext().getApplicationContext();
        trabajoBluetooth("Buscando MXW-W5…", () -> ImpresoraMxw.buscar(app), this::elegirImpresora);
    }

    private void elegirImpresora(List<BluetoothDevice> dispositivos) {
        HojaOpciones hoja = HojaOpciones.con(requireContext(),
                dispositivos.isEmpty() ? "No encontré MXW-W5" : "Elige la impresora");
        if (dispositivos.isEmpty()) {
            hoja.subtitulo("Enciéndela y pulsa DISCONNECT en nRF Connect si está conectada.");
            hoja.opcion(R.drawable.ic_imprimir, "Volver a buscar", this::imprimirMxw);
        }
        for (BluetoothDevice dispositivo : dispositivos) {
            hoja.opcion(R.drawable.ic_imprimir, ImpresoraMxw.MODELO, dispositivo.getAddress(),
                    () -> enviarTicketMxw(dispositivo));
        }
        hoja.opcion(R.drawable.ic_imprimir, "Conectar por dirección", this::pedirDireccionImpresora);
        hoja.mostrar();
    }

    private boolean faltaPermisoConexionImpresora() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                && ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.BLUETOOTH_CONNECT)
                != PackageManager.PERMISSION_GRANTED;
    }

    private void imprimirConMxwGuardada() {
        if (binding == null || trabajoImpresora != null) return;
        if (faltaPermisoConexionImpresora()) {
            permisoImpresoraGuardada.launch(Manifest.permission.BLUETOOTH_CONNECT);
            return;
        }
        Context contexto = requireContext();
        String direccion = Preferencias.getImpresoraMxw(contexto);
        if (direccion.isEmpty()) {
            imprimirMxw();
            return;
        }
        try {
            enviarTicketMxw(ImpresoraMxw.porDireccion(contexto, direccion));
        } catch (IllegalArgumentException e) {
            mensaje("La dirección guardada no es válida. Busca la impresora otra vez.");
        } catch (IOException e) {
            mensaje(e.getMessage());
        } catch (SecurityException e) {
            mensaje("Concede el permiso de dispositivos cercanos para conectar la impresora.");
        }
    }

    private void pedirDireccionImpresora() {
        if (binding == null || trabajoImpresora != null) return;
        if (faltaPermisoConexionImpresora()) {
            permisoConexionImpresora.launch(Manifest.permission.BLUETOOTH_CONNECT);
        } else {
            mostrarDireccionImpresora();
        }
    }

    private void mostrarDireccionImpresora() {
        Context contexto = requireContext();
        EditText campo = new EditText(contexto);
        campo.setSingleLine(true);
        campo.setHint("00:00:00:00:00:00");
        campo.setContentDescription("Dirección Bluetooth de la impresora");
        FrameLayout marco = new FrameLayout(contexto);
        int margen = Math.round(24 * contexto.getResources().getDisplayMetrics().density);
        marco.setPadding(margen, 0, margen, 0);
        marco.addView(campo);
        AlertDialog dialogo = new MaterialAlertDialogBuilder(contexto)
                .setTitle("Dirección de la MXW-W5")
                .setMessage("Escribe la dirección Bluetooth que aparece debajo del nombre de la impresora.")
                .setView(marco)
                .setNegativeButton("Cancelar", null)
                .setPositiveButton("Conectar e imprimir", null)
                .show();
        dialogo.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            if (binding == null) {
                dialogo.dismiss();
                return;
            }
            try {
                BluetoothDevice dispositivo = ImpresoraMxw.porDireccion(contexto, campo.getText().toString());
                dialogo.dismiss();
                enviarTicketMxw(dispositivo);
            } catch (IllegalArgumentException e) {
                campo.setError(e.getMessage());
            } catch (IOException e) {
                mensaje(e.getMessage());
            } catch (SecurityException e) {
                mensaje("Concede el permiso de dispositivos cercanos para conectar la impresora.");
            }
        });
    }

    private void enviarTicketMxw(BluetoothDevice dispositivo) {
        if (binding == null || trabajoImpresora != null) return;
        TicketPdf.Archivo t = ticket();
        if (t == null) return;
        Context app = requireContext().getApplicationContext();
        TicketPdf.Diseno diseno = disenoTicket;
        trabajoBluetooth("Enviando ticket a MXW-W5…", () -> {
            boolean confirmado = ImpresoraMxw.imprimir(app, dispositivo, diseno);
            // Para llegar aquí la MXW-W5 aceptó el trabajo y se enviaron los píxeles.
            // Algunos modelos omiten la confirmación del papel al terminar.
            Preferencias.guardarImpresoraMxw(app, dispositivo.getAddress());
            return confirmado;
        }, confirmado -> mensaje(confirmado ? "Ticket impreso"
                        : "La impresora no confirmó el resultado. Revisa el papel antes de volver a imprimir."));
    }

    private <T> void trabajoBluetooth(String aviso, Callable<T> trabajo, Consumer<T> terminado) {
        FragmentVentaRegistradaBinding vista = binding;
        vista.btnImprimir.setEnabled(false);
        mensaje(aviso);
        trabajoImpresora = HILO_IMPRESION.submit(() -> {
            try {
                T resultado = trabajo.call();
                principal.post(() -> {
                    if (terminarTrabajoBluetooth(vista)) terminado.accept(resultado);
                });
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                principal.post(() -> {
                    if (!terminarTrabajoBluetooth(vista)) return;
                    if (e instanceof SecurityException) {
                        mensaje("Se necesita permiso de Bluetooth para usar la impresora.");
                    } else {
                        mensaje(e instanceof IOException ? e.getMessage() : "No se pudo usar la impresora.");
                    }
                });
            }
        });
    }

    private boolean terminarTrabajoBluetooth(FragmentVentaRegistradaBinding vista) {
        if (binding != vista) return false;
        trabajoImpresora = null;
        vista.btnImprimir.setEnabled(true);
        return true;
    }

    private void imprimirConAndroid() {
        TicketPdf.Archivo t = ticket();
        if (t == null) return;
        Impresion.imprimir(requireContext(), t.pdf, "Ticket " + texto(venta.folio), t.altoPuntos);
    }

    private void guardarEn(@Nullable Uri destino) {
        if (destino == null || !isAdded()) return;   // canceló
        TicketPdf.Archivo t = ticket();
        if (t == null) return;
        try (InputStream entrada = new FileInputStream(t.pdf);
             OutputStream salida = requireContext().getContentResolver().openOutputStream(destino)) {
            if (salida == null) throw new IOException("No se pudo abrir el destino");
            byte[] bloque = new byte[8192];
            int leidos;
            while ((leidos = entrada.read(bloque)) > 0) {
                salida.write(bloque, 0, leidos);
            }
            Aviso.mostrar(getActivity(), "Ticket guardado", R.drawable.ic_descargar);
        } catch (IOException e) {
            mensaje("No se pudo guardar: " + e.getMessage());
        }
    }

    private void masOpciones() {
        HojaOpciones hoja = HojaOpciones.con(requireContext(), "Ticket " + texto(venta.folio))
                .subtitulo(texto(venta.pacienteNombre) + " · " + Formato.moneda(venta.total))
                .opcion(R.drawable.ic_compartir, "Compartir con otra app", "Correo, Drive, Telegram…", () -> {
                    TicketPdf.Archivo t = ticket();
                    if (t != null) Pdf.compartir(requireContext(), t.pdf);
                })
                .opcion(R.drawable.ic_documento, "Nota de venta tamaño carta", "El formato de antes, en hoja carta", this::notaCarta);
        if (venta.tieneSeguimiento()) {
            hoja.opcion(R.drawable.ic_copiar, "Copiar enlace de seguimiento", "Comparte el estado del pedido o el saldo", () -> {
                ClipboardManager portapapeles = (ClipboardManager) requireContext().getSystemService(Context.CLIPBOARD_SERVICE);
                if (portapapeles == null) return;
                portapapeles.setPrimaryClip(ClipData.newPlainText("Seguimiento", Seguimientos.url(venta.seguimiento)));
                Aviso.mostrar(getActivity(), "Enlace copiado", R.drawable.ic_copiar);
            });
        }
        hoja.mostrar();
    }

    private void notaCarta() {
        try {
            File pdf = Pdf.notaVenta(requireContext(), Sesion.getOptica(), venta);
            Documentos.registrar(pdf, Documento.NOTA_VENTA, "Nota de venta · " + Formato.moneda(venta.total),
                    venta.id, venta.pacienteNombre);
            Pdf.compartir(requireContext(), pdf);
        } catch (IOException e) {
            mensaje("No se pudo crear el PDF: " + e.getMessage());
        }
    }

    // ---------------- Utilidades ----------------

    private static String texto(@Nullable String s) {
        return s == null ? "" : s.trim();
    }

    private void mensaje(String texto) {
        if (getContext() != null) Toast.makeText(getContext(), texto, Toast.LENGTH_LONG).show();
    }

    @Override
    public void onDestroyView() {
        if (trabajoImpresora != null) {
            trabajoImpresora.cancel(true);
            trabajoImpresora = null;
        }
        super.onDestroyView();
        binding = null;
    }
}
