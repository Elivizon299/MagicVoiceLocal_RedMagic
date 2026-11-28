package dev.magicvoice.local;

import android.content.Context;
import android.graphics.*;
import android.view.View;
import java.io.IOException;
import java.io.InputStream;

final class PanelIcon extends View {
    private static final int[][] REGIONS = {
        {109,152,133,176}, {290,151,318,176}, {473,151,500,176},
        {110,267,132,291}, {292,266,316,291}, {473,266,500,290},
        {33,30,59,55}, {33,676,54,696}, {545,32,567,54}
    };
    private static final Bitmap[] masks = new Bitmap[REGIONS.length];
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Bitmap mask;
    PanelIcon(Context context, int icon, int color) {
        super(context);
        mask = mask(context, icon);
        tint(color);
    }
    void tint(int color) {
        paint.setColorFilter(new PorterDuffColorFilter(color, PorterDuff.Mode.SRC_IN));
        invalidate();
    }
    @Override protected void onDraw(Canvas canvas) {
        if (mask != null) canvas.drawBitmap(mask, null, new Rect(0,0,getWidth(),getHeight()), paint);
    }
    private static synchronized Bitmap mask(Context context, int icon) {
        if (masks[icon] != null) return masks[icon];
        try (InputStream stream=context.getAssets().open("panel-reference.jpg")) {
            Bitmap source=BitmapFactory.decodeStream(stream);
            if (source == null) return null;
            try {
                for (int index=0; index<REGIONS.length; index++) {
                    int[] r=REGIONS[index];
                    int w=r[2]-r[0], h=r[3]-r[1];
                    int[] pixels=new int[w*h];
                    source.getPixels(pixels,0,w,r[0],r[1],w,h);
                    int base=index==0?52:index==6?15:index==7?15:index==8?42:26;
                    for(int i=0;i<pixels.length;i++) {
                        int v=index==8 ? Color.green(pixels[i]) : Color.red(pixels[i]);
                        int alpha=Math.max(0,Math.min(255,(v-base-9)*255/(index==8?195:148)));
                        pixels[i]=(alpha<<24)|0xffffff;
                    }
                    masks[index]=Bitmap.createBitmap(pixels,w,h,Bitmap.Config.ARGB_8888);
                }
                return masks[icon];
            } finally {
                source.recycle();
            }
        } catch(IOException failure) {
            return null;
        }
    }
}
