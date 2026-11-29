package mx.itch.opticaapp.ui.venta;

import android.content.Context;
import android.graphics.Canvas;
import android.util.AttributeSet;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import mx.itch.opticaapp.util.TicketPdf;

/** Muestra el mismo dibujo que se envía a la impresora y al PDF. */
public final class VistaTicket extends View {
    @Nullable private TicketPdf.Diseno diseno;

    public VistaTicket(Context context, AttributeSet attrs) {
        super(context, attrs);
    }

    void mostrar(TicketPdf.Diseno diseno) {
        this.diseno = diseno;
        setContentDescription(diseno.descripcion);
        requestLayout();
        invalidate();
    }

    @Override
    protected void onMeasure(int anchoSpec, int altoSpec) {
        int ancho = MeasureSpec.getSize(anchoSpec);
        int disponible = Math.max(0, ancho - getPaddingLeft() - getPaddingRight());
        int alto = diseno == null ? 0 : (int) Math.ceil(diseno.alto * escala(disponible));
        setMeasuredDimension(ancho, resolveSize(alto + getPaddingTop() + getPaddingBottom(), altoSpec));
    }

    @Override
    protected void onDraw(@NonNull Canvas canvas) {
        super.onDraw(canvas);
        if (diseno == null) return;
        float escala = escala(getWidth() - getPaddingLeft() - getPaddingRight());
        int guardado = canvas.save();
        canvas.translate(getPaddingLeft(), getPaddingTop());
        canvas.scale(escala, escala);
        diseno.dibujar(canvas);
        canvas.restoreToCount(guardado);
    }

    private static float escala(int ancho) {
        return (float) ancho / TicketPdf.ANCHO_TERMICO;
    }
}

