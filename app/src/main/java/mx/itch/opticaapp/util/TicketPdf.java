package mx.itch.opticaapp.util;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Paint;
import android.graphics.Picture;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.pdf.PdfDocument;

import androidx.annotation.Nullable;

import com.google.zxing.common.BitMatrix;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import mx.itch.opticaapp.R;
import mx.itch.opticaapp.data.Seguimientos;
import mx.itch.opticaapp.model.ItemVenta;
import mx.itch.opticaapp.model.Optica;
import mx.itch.opticaapp.model.Venta;

/** Diseño único del ticket en puntos del cabezal, con salida PDF para rollo de 58 mm. */
public final class TicketPdf {

    public static final int ANCHO_TERMICO = 384;
    private static final int ANCHO_PDF = 164;
    private static final float ESCALA_PDF = 48f * 72f / (25.4f * ANCHO_TERMICO);
    private static final float MARGEN = 12;
    private static final float DERECHA = ANCHO_TERMICO - MARGEN;
    private static final float CUERPO = 20;
    private static final float CHICA = 17;
    private static final float ESPACIO_COLUMNAS = 8;

    private static final Typeface NEGRITA = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD);
    private static final Locale MX = Locale.forLanguageTag("es-MX");

    private TicketPdf() {
    }

    public static final class Archivo {
        public final File pdf;
        public final float altoPuntos;

        Archivo(File pdf, float altoPuntos) {
            this.pdf = pdf;
            this.altoPuntos = altoPuntos;
        }
    }

    /** Medidas y contenido compartidos por la vista previa, el PDF y la impresión directa. */
    public static final class Diseno {
        public final int alto;
        public final String descripcion;
        private final Optica optica;
        private final Venta venta;
        @Nullable private final Bitmap logo;
        @Nullable private final Bitmap iconoApp;
        @Nullable private final BitMatrix qrSeguimiento;

        public Diseno(Context contexto, Optica optica, Venta venta) {
            this.optica = optica;
            this.venta = venta;
            logo = Imagenes.decodificar(optica.logoUrl);
            iconoApp = crearIconoApp(contexto);
            String token = texto(venta.seguimiento);
            qrSeguimiento = token.isEmpty() ? null : Qr.matriz(Seguimientos.url(token));
            Lienzo medida = new Lienzo(null);
            contenido(medida, optica, venta, logo, iconoApp, qrSeguimiento);
            alto = (int) Math.ceil(medida.y + 22);
            descripcion = medida.descripcion.toString();
        }

        public void dibujar(Canvas canvas) {
            contenido(new Lienzo(canvas), optica, venta, logo, iconoApp, qrSeguimiento);
        }

        public byte[] rasterizar() throws IOException, InterruptedException {
            int filas = Math.max(90, alto);
            if (filas > 0xFFFF) throw new IOException("El ticket es demasiado largo para la MXW-W5.");
            int bytesPorFila = ANCHO_TERMICO / 8;
            byte[] raster = new byte[filas * bytesPorFila];
            Picture papel = new Picture();
            try {
                dibujar(papel.beginRecording(ANCHO_TERMICO, alto));
            } finally {
                papel.endRecording();
            }

            Bitmap franja = Bitmap.createBitmap(ANCHO_TERMICO, Math.min(256, alto), Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(franja);
            int[] fila = new int[ANCHO_TERMICO];
            try {
                for (int inicio = 0; inicio < alto; inicio += franja.getHeight()) {
                    if (Thread.interrupted()) throw new InterruptedException();
                    franja.eraseColor(Color.WHITE);
                    int guardado = canvas.save();
                    canvas.translate(0, -inicio);
                    canvas.drawPicture(papel);
                    canvas.restoreToCount(guardado);
                    int altoFranja = Math.min(franja.getHeight(), alto - inicio);
                    for (int y = 0; y < altoFranja; y++) {
                        franja.getPixels(fila, 0, ANCHO_TERMICO, 0, y, ANCHO_TERMICO, 1);
                        int desplazamiento = (inicio + y) * bytesPorFila;
                        for (int x = 0; x < ANCHO_TERMICO; x++) {
                            int color = fila[x];
                            int brillo = 299 * Color.red(color) + 587 * Color.green(color) + 114 * Color.blue(color);
                            if (brillo < 140_000) raster[desplazamiento + x / 8] |= (byte) (1 << (x % 8));
                        }
                    }
                }
            } finally {
                franja.recycle();
            }
            return raster;
        }
    }

    public static Archivo crear(Context context, Diseno diseno) throws IOException {
        int alto = (int) Math.ceil(diseno.alto * ESCALA_PDF);
        File carpeta = new File(context.getCacheDir(), "pdf");
        if (!carpeta.isDirectory() && !carpeta.mkdirs()) {
            throw new IOException("No se pudo preparar la carpeta de tickets.");
        }
        String folio = diseno.venta.folio == null ? String.valueOf(System.currentTimeMillis()) : diseno.venta.folio;
        File archivo = new File(carpeta, "ticket_" + folio.replaceAll("[^A-Za-z0-9-]", "") + ".pdf");
        PdfDocument documento = new PdfDocument();
        try {
            PdfDocument.Page pagina = documento.startPage(new PdfDocument.PageInfo.Builder(ANCHO_PDF, alto, 1).create());
            Canvas canvas = pagina.getCanvas();
            canvas.drawColor(Color.WHITE);
            canvas.translate((ANCHO_PDF - ANCHO_TERMICO * ESCALA_PDF) / 2, 0);
            canvas.scale(ESCALA_PDF, ESCALA_PDF);
            diseno.dibujar(canvas);
            documento.finishPage(pagina);
            try (FileOutputStream salida = new FileOutputStream(archivo)) {
                documento.writeTo(salida);
            }
        } finally {
            documento.close();
        }
        return new Archivo(archivo, alto);
    }

    @Nullable
    private static Bitmap crearIconoApp(Context contexto) {
        // Es el mismo dibujo de lentes que utiliza el icono adaptativo del lanzador.
        Drawable lentes = contexto.getDrawable(R.drawable.ic_launcher_foreground);
        if (lentes == null) return null;
        int lado = 36;
        Bitmap icono = Bitmap.createBitmap(lado, lado, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(icono);
        Paint borde = new Paint(Paint.ANTI_ALIAS_FLAG);
        borde.setColor(Color.BLACK);
        borde.setStyle(Paint.Style.STROKE);
        borde.setStrokeWidth(2);
        canvas.drawCircle(lado / 2f, lado / 2f, lado / 2f - 2, borde);
        // El vector incluye el espacio de seguridad del icono adaptativo.
        lentes = lentes.mutate();
        lentes.setTint(Color.BLACK);
        lentes.setBounds(-18, -18, lado + 18, lado + 18);
        lentes.draw(canvas);
        return icono;
    }

    private static void contenido(Lienzo l, Optica o, Venta v, @Nullable Bitmap logo,
                                  @Nullable Bitmap iconoApp, @Nullable BitMatrix qrSeguimiento) {
        l.logo(logo);
        l.fuente(Typeface.DEFAULT_BOLD, 30);
        String nombre = texto(o.nombre);
        l.centro(nombre.isEmpty() ? "ÓPTICA" : nombre.toUpperCase(MX));
        l.fuente(NEGRITA, CUERPO);
        if (!texto(o.direccion).isEmpty()) l.centro(texto(o.direccion));
        if (!texto(o.estado).isEmpty()) l.centro(texto(o.estado));
        if (!texto(o.telefono).isEmpty()) l.centro("TEL. " + Formato.telefono(o.telefono));

        l.separador(false);
        l.derecha(Fechas.conHora(v.fecha));
        l.par("TICKET", texto(v.folio));
        if (!texto(v.vendedorNombre).isEmpty()) l.par("ATENDIÓ", texto(v.vendedorNombre));
        String cliente = texto(v.pacienteNombre);
        l.par("CLIENTE", cliente.isEmpty() ? "Público general" : cliente);
        l.y += 10;

        l.productos(v.items);
        l.separador(false);
        if (v.tieneIvaDesglosado()) {
            l.fuente(NEGRITA, CUERPO);
            l.par("SUBTOTAL", Formato.moneda(v.subtotalSinIva));
            l.par(TotalesVenta.etiquetaIva(v.tasaIva), Formato.moneda(v.iva));
        }
        l.fuente(NEGRITA, 27);
        l.par("TOTAL", Formato.moneda(v.total));
        l.fuente(NEGRITA, CUERPO);
        String pago = texto(v.metodoPago);
        if (!pago.isEmpty()) l.par("FORMA DE PAGO", pago);
        l.par(v.saldo > 0 ? "ANTICIPO" : "PAGADO", Formato.moneda(v.anticipo));
        if (v.recibido > 0) {
            l.par("PAGÓ CON", Formato.moneda(v.recibido));
            l.par("CAMBIO", Formato.moneda(v.cambio));
        }
        if (v.saldo > 0) {
            l.fuente(NEGRITA, 19);
            l.par("SALDO PENDIENTE", Formato.moneda(v.saldo));
        }

        if (v.tieneOrden()) {
            l.separador(false);
            l.fuente(NEGRITA, CUERPO);
            l.par("ORDEN", texto(v.ordenFolio));
            if (!texto(v.ordenDescripcion).isEmpty()) l.izquierda("Trabajo: " + texto(v.ordenDescripcion));
            if (v.fechaEntrega != null) l.par("ENTREGA EST.", Fechas.corta(v.fechaEntrega));
            l.izquierda("Presenta este ticket para recoger tus lentes.");
        }

        l.separador(false);
        l.fuente(NEGRITA, 19);
        l.centro("GRACIAS POR TU COMPRA");
        l.fuente(NEGRITA, CHICA);
        l.centro("Este comprobante no es una factura.");
        if (qrSeguimiento != null) {
            l.qr(qrSeguimiento);
            l.centro(v.tieneOrden() ? "Escanea para consultar tu pedido" : "Escanea para consultar tu saldo");
        }
        l.firmaApp(iconoApp);
    }

    private static String texto(@Nullable String s) {
        return s == null ? "" : s.trim();
    }

    private static final class Lienzo {
        @Nullable private final Canvas canvas;
        private final Paint tinta = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final StringBuilder descripcion = new StringBuilder();
        private float y = 18;

        Lienzo(@Nullable Canvas canvas) {
            this.canvas = canvas;
            tinta.setColor(Color.BLACK);
        }

        void fuente(Typeface tipo, float tamano) {
            tinta.setTypeface(tipo);
            tinta.setTextSize(tamano);
        }

        private float ancho() {
            return DERECHA - MARGEN;
        }

        private float avance() {
            return (float) Math.ceil(tinta.getTextSize() * 1.36f);
        }

        private void dibujar(String texto, float x, float base, Paint.Align align) {
            if (canvas == null) return;
            tinta.setTextAlign(align);
            canvas.drawText(texto, x, base, tinta);
        }

        private void anotar(String texto) {
            if (canvas == null && !texto.isEmpty()) descripcion.append(texto).append('\n');
        }

        void izquierda(String texto) {
            bloque(texto, MARGEN, Paint.Align.LEFT);
        }

        void centro(String texto) {
            bloque(texto, ANCHO_TERMICO / 2f, Paint.Align.CENTER);
        }

        void derecha(String texto) {
            bloque(texto, DERECHA, Paint.Align.RIGHT);
        }

        private void bloque(String texto, float x, Paint.Align align) {
            anotar(texto);
            for (String linea : envolver(texto, ancho())) {
                dibujar(linea, x, y + tinta.getTextSize(), align);
                y += avance();
            }
        }

        void par(String etiqueta, String valor) {
            float disponible = ancho() - tinta.measureText(etiqueta) - 14;
            if (disponible < Math.min(tinta.measureText(valor), ancho() / 2)) {
                izquierda(etiqueta);
                derecha(valor);
                return;
            }
            anotar(etiqueta + ": " + valor);
            dibujar(etiqueta, MARGEN, y + tinta.getTextSize(), Paint.Align.LEFT);
            for (String linea : envolver(valor, disponible)) {
                dibujar(linea, DERECHA, y + tinta.getTextSize(), Paint.Align.RIGHT);
                y += avance();
            }
        }

        void productos(@Nullable List<ItemVenta> todos) {
            fuente(NEGRITA, CHICA);
            float cant = tinta.measureText("CANT");
            float precio = tinta.measureText("PRECIO");
            float importe = tinta.measureText("IMPORTE");
            float encabezadoDescripcion = tinta.measureText("DESCRIPCIÓN");
            long unidades = 0;

            fuente(NEGRITA, CUERPO);
            if (todos != null) {
                for (ItemVenta item : todos) {
                    if (item == null) continue;
                    cant = Math.max(cant, tinta.measureText(String.valueOf(item.cantidad)));
                    precio = Math.max(precio, tinta.measureText(Formato.moneda(item.precio)));
                    importe = Math.max(importe, tinta.measureText(Formato.moneda(item.subtotal())));
                    unidades += item.cantidad;
                }
            }

            float nombreX = MARGEN + cant + ESPACIO_COLUMNAS;
            float precioX = DERECHA - importe - ESPACIO_COLUMNAS;
            float nombreAncho = precioX - precio - ESPACIO_COLUMNAS - nombreX;
            boolean cifrasEnLinea = nombreX <= precioX - precio;
            boolean encabezadoEnLinea = nombreAncho >= encabezadoDescripcion;
            fuente(NEGRITA, CHICA);
            float base = y + CHICA;
            if (cifrasEnLinea) {
                dibujar("CANT", MARGEN, base, Paint.Align.LEFT);
                if (encabezadoEnLinea) dibujar("DESCRIPCIÓN", nombreX, base, Paint.Align.LEFT);
                dibujar("PRECIO", precioX, base, Paint.Align.RIGHT);
                dibujar("IMPORTE", DERECHA, base, Paint.Align.RIGHT);
                y += avance();
            } else {
                izquierda("CANTIDAD Y DESCRIPCIÓN");
            }
            separador(true);

            fuente(NEGRITA, CUERPO);
            if (todos != null) {
                for (ItemVenta item : todos) {
                    if (item == null) continue;
                    String nombre = texto(item.nombre);
                    String cantidad = String.valueOf(item.cantidad);
                    String unitario = Formato.moneda(item.precio);
                    String total = Formato.moneda(item.subtotal());
                    if (cifrasEnLinea) {
                        anotar(cantidad + " " + nombre + ". Precio " + unitario + ". Importe " + total);
                        base = y + CUERPO;
                        dibujar(cantidad, MARGEN, base, Paint.Align.LEFT);
                        dibujar(unitario, precioX, base, Paint.Align.RIGHT);
                        dibujar(total, DERECHA, base, Paint.Align.RIGHT);
                        if (encabezadoEnLinea && tinta.measureText(nombre) <= nombreAncho) {
                            dibujar(nombre, nombreX, base, Paint.Align.LEFT);
                            y += avance();
                        } else {
                            y += avance();
                            for (String linea : envolver(nombre, ancho())) {
                                dibujar(linea, MARGEN, y + CUERPO, Paint.Align.LEFT);
                                y += avance();
                            }
                        }
                    } else {
                        izquierda(cantidad + " × " + nombre);
                        par("PRECIO", unitario);
                        par("IMPORTE", total);
                    }
                    y += 5;
                }
            }
            fuente(NEGRITA, CHICA);
            y += 8;
            par("ARTÍCULOS", String.valueOf(unidades));
        }

        void separador(boolean fuerte) {
            y += fuerte ? 5 : 12;
            if (canvas != null) {
                for (float x = MARGEN; x < DERECHA; x += 12) {
                    canvas.drawRect(x, y, Math.min(x + 8, DERECHA), y + (fuerte ? 2 : 1), tinta);
                }
            }
            y += fuerte ? 9 : 13;
        }

        void logo(@Nullable Bitmap logo) {
            if (logo == null) return;
            float escala = Math.min(124f / logo.getWidth(), 64f / logo.getHeight());
            float ancho = logo.getWidth() * escala;
            float alto = logo.getHeight() * escala;
            if (canvas != null) {
                float x = (ANCHO_TERMICO - ancho) / 2f;
                Paint pintura = new Paint(Paint.FILTER_BITMAP_FLAG);
                ColorMatrix gris = new ColorMatrix();
                gris.setSaturation(0);
                pintura.setColorFilter(new ColorMatrixColorFilter(gris));
                canvas.drawBitmap(logo, null, new RectF(x, y, x + ancho, y + alto), pintura);
            }
            y += alto + 8;
        }

        void qr(BitMatrix matriz) {
            int margenModulos = 4;
            int modulos = matriz.getWidth() + 2 * margenModulos;
            int escala = Math.max(1, 220 / modulos);
            int margen = margenModulos * escala;
            int lado = matriz.getWidth() * escala;
            int x = (ANCHO_TERMICO - lado) / 2;
            int arriba = (int) Math.ceil(y) + margen;
            if (canvas != null) {
                Qr.dibujar(canvas, matriz, x, arriba, lado, Color.BLACK);
            }
            y = arriba + lado + margen;
        }

        void firmaApp(@Nullable Bitmap icono) {
            String firma = "Generado con Óptica App";
            y += 12;
            if (icono == null) {
                centro(firma);
                return;
            }
            anotar(firma);
            if (canvas != null) {
                float anchoTotal = icono.getWidth() + 8 + tinta.measureText(firma);
                float x = (ANCHO_TERMICO - anchoTotal) / 2;
                canvas.drawBitmap(icono, null, new RectF(x, y, x + icono.getWidth(), y + icono.getHeight()), null);
                Paint.FontMetrics metricas = tinta.getFontMetrics();
                float base = y + (icono.getHeight() - metricas.ascent - metricas.descent) / 2f;
                dibujar(firma, x + icono.getWidth() + 8, base, Paint.Align.LEFT);
            }
            y += icono.getHeight();
        }

        private List<String> envolver(String texto, float espacio) {
            List<String> lineas = new ArrayList<>();
            String actual = "";
            for (String palabra : texto.split("\\s+")) {
                String prueba = actual.isEmpty() ? palabra : actual + " " + palabra;
                if (tinta.measureText(prueba) <= espacio) {
                    actual = prueba;
                    continue;
                }
                if (!actual.isEmpty()) lineas.add(actual);
                while (!palabra.isEmpty() && tinta.measureText(palabra) > espacio) {
                    int caben = tinta.breakText(palabra, true, espacio, null);
                    if (caben == 0 || (caben < palabra.length() && Character.isLowSurrogate(palabra.charAt(caben)))) {
                        caben = caben > 1 ? caben - 1 : Character.charCount(palabra.codePointAt(0));
                    }
                    lineas.add(palabra.substring(0, caben));
                    palabra = palabra.substring(caben);
                }
                actual = palabra;
            }
            if (!actual.isEmpty() || lineas.isEmpty()) lineas.add(actual);
            return lineas;
        }
    }
}

