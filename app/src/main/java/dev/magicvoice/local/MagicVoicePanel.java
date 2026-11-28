package dev.magicvoice.local;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.*;
import android.graphics.drawable.shapes.OvalShape;
import android.util.TypedValue;
import android.view.*;
import android.widget.*;

final class MagicVoicePanel extends ScrollView {
    interface Move { void move(int dx, int dy); }
    private static final int RED=0xffeb5264, WHITE=0xfff3f3f5, MUTED=0xffa0a1a8;
    private static final int PANEL=0xef101116, TILE=0xff191c24, EDGE=0xff30323b;
    private static final int[] EFFECT={0,1,2,-1,3,-1};
    private static final String[] NAMES={"Original","Bass","High","Robot","Demon","Echo"};
    private static final String[] LABELS={"Оригинал","Низкий","Высокий","Робот · недоступно","Демон","Эхо · недоступно"};
    private final VoiceController voice;
    private final int maxHeight;
    private final float scale;
    private final FrameLayout body;
    private final FrameLayout[] tiles=new FrameLayout[6];
    private final PanelIcon[] icons=new PanelIcon[6];
    private final TextView status, indicator, selected, test, volumeHint;
    private final Switch monitor;
    private final ProgressBar meter;
    private final SeekBar volume;
    private int drawn=-1;
    private boolean updating;
    private final Runnable hideVolume = this::showMeter;

    MagicVoicePanel(Context context, VoiceController voice, int width, int maxHeight,
                    Runnable close, Runnable testAction, Move move) {
        super(context);
        this.voice=voice; this.maxHeight=maxHeight; scale=width/574f;
        setVerticalScrollBarEnabled(false);
        setOverScrollMode(OVER_SCROLL_NEVER);
        setBackground(box(PANEL,19,0));
        setClipToOutline(true);
        body=new FrameLayout(context);
        addView(body,new LayoutParams(-1,px(874)));
        put(body,new PanelIcon(context,6,RED),33,30,26,25);
        put(body,text("MAGIC VOICE",20,WHITE,true,Gravity.CENTER_VERTICAL),68,18,231,30);
        put(body,text("LOCAL ENGINE / OFFLINE",10,RED,false,Gravity.CENTER_VERTICAL),68,46,231,21);
        View drag = new View(context);
        drag.setContentDescription("Переместить панель");
        put(body,drag,30,15,477,64);
        drag.setOnTouchListener(new OnTouchListener() {
            float x,y;
            public boolean onTouch(View v, MotionEvent e) {
                if(e.getActionMasked()==MotionEvent.ACTION_DOWN){
                    x=e.getRawX(); y=e.getRawY(); requestDisallowInterceptTouchEvent(true);
                } else if(e.getActionMasked()==MotionEvent.ACTION_MOVE){
                    move.move(Math.round(e.getRawX()-x),Math.round(e.getRawY()-y));
                    x=e.getRawX();y=e.getRawY();
                }
                return true;
            }
        });
        View circle=new View(context);circle.setBackground(box(0xffbc2438,23,0));
        put(body,circle,538,24,36,36);
        put(body,new PanelIcon(context,8,WHITE),545,32,22,22);
        TextView power=text("",16,WHITE,false,Gravity.CENTER);
        power.setContentDescription("Закрыть панель MagicVoice");
        power.setOnClickListener(v->close.run());
        put(body,power,523,12,63,62);
        divider(87);
        put(body,text("ГОЛОСОВЫЕ ЭФФЕКТЫ",10,MUTED,false,Gravity.CENTER_VERTICAL),34,105,240,24);
        status=text("",10,MUTED,false,Gravity.RIGHT|Gravity.CENTER_VERTICAL);
        put(body,status,384,105,190,24);
        for(int i=0;i<tiles.length;i++){
            final int index=i;
            FrameLayout tile=new FrameLayout(context); tiles[i]=tile;
            int x=34+(i%3)*183, y=138+(i/3)*114;
            put(body,tile,x,y,175,107);
            icons[i]=new PanelIcon(context,i,WHITE);
            int[] widths={24,28,27,22,24,27};
            int[] heights={24,25,25,24,25,24};
            place(tile,icons[i],(175-widths[i])/2,13,widths[i],heights[i]);
            place(tile,text(NAMES[i],15,WHITE,false,Gravity.CENTER),0,41,175,29);
            place(tile,text(LABELS[i],12,MUTED,false,Gravity.CENTER),0,69,175,28);
            tile.setContentDescription(NAMES[i]+", "+LABELS[i]);
            if(EFFECT[i]>=0) tile.setOnClickListener(v->{voice.choose(EFFECT[index]);refresh();});
            else tile.setEnabled(false);
        }
        divider(380);
        lockedSlider("Тембр",402,456,494,"Грубый","Мягкий");
        lockedSlider("Тональность",517,571,608,"Низкая","Высокая");
        divider(640);
        put(body,new PanelIcon(context,7,MUTED),33,676,21,20);
        TextView monitorTitle=text("Прослушать себя",14,WHITE,true,Gravity.CENTER_VERTICAL);
        put(body,monitorTitle,61,663,300,27);
        monitorTitle.setOnLongClickListener(v->{showVolume();return true;});
        monitorTitle.setContentDescription("Прослушать себя. Удерживайте для настройки громкости.");
        volumeHint=text("Мониторинг голоса",12,MUTED,false,Gravity.CENTER_VERTICAL);
        put(body,volumeHint,61,685,380,29);
        volumeHint.setOnClickListener(v->showVolume());
        monitor=new Switch(context);
        monitor.setPadding(0,0,0,0);
        monitor.setSwitchMinWidth(px(45));
        monitor.setShowText(false);
        monitor.setSplitTrack(false);
        GradientDrawable thumb=box(WHITE,12,0);
        thumb.setSize(px(19),px(19));
        monitor.setThumbDrawable(thumb);
        StateListDrawable tracks=new StateListDrawable();
        GradientDrawable on=box(0xff853143,15,0), off=box(0xff383c47,15,0);
        on.setSize(px(45),px(27)); off.setSize(px(45),px(27));
        tracks.addState(new int[]{android.R.attr.state_checked},on);
        tracks.addState(new int[0],off);
        monitor.setTrackDrawable(tracks);
        monitor.setContentDescription("Мониторинг голоса");
        monitor.setOnCheckedChangeListener((button,value)->{if(!updating)voice.setMonitor(value);});
        put(body,monitor,518,662,57,48);
        meter=new ProgressBar(context,null,android.R.attr.progressBarStyleHorizontal);
        meter.setMax(100);
        meter.setProgressTintList(ColorStateList.valueOf(RED));
        meter.setProgressBackgroundTintList(ColorStateList.valueOf(EDGE));
        View signalBg=new View(context);signalBg.setBackground(box(0xff171922,8,0));
        put(body,signalBg,34,723,540,52);
        put(body,meter,175,744,258,10);
        meter.setContentDescription("Уровень RMS, не осциллограмма");
        volume=slider(voice.volume(),true);
        volume.setContentDescription("Громкость мониторинга");
        put(body,volume,45,727,518,43);
        volume.setVisibility(GONE);
        volume.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
            public void onProgressChanged(SeekBar bar,int value,boolean user){
                if(user){voice.setVolume(value);volumeHint.setText("Громкость: "+value+"%");}
            }
            public void onStartTrackingTouch(SeekBar bar){removeCallbacks(hideVolume);}
            public void onStopTrackingTouch(SeekBar bar){postDelayed(hideVolume,5000);}
        });
        indicator=text("",12,MUTED,false,Gravity.CENTER_VERTICAL);
        selected=text("",12,MUTED,false,Gravity.RIGHT|Gravity.CENTER_VERTICAL);
        put(body,indicator,34,783,398,29); put(body,selected,435,783,139,29);
        put(body,button("Сбросить",0x00101116,0xff4d5057,()->{voice.resetPanel();showMeter();refresh();}),34,821,267,38);
        test=button("Тест голоса",0xff414141,0,testAction);
        put(body,test,308,821,266,38);
        refresh();
    }

    private void lockedSlider(String label,int heading,int track,int legend,String min,String max){
        put(body,text(label,15,WHITE,true,Gravity.CENTER_VERTICAL),34,heading,350,26);
        TextView locked=text("0.00",14,RED,false,Gravity.RIGHT|Gravity.CENTER_VERTICAL);
        locked.setContentDescription(label+": независимая настройка недоступна");
        put(body,locked,476,heading,98,26);
        SeekBar bar=slider(50,false); bar.setContentDescription(label+": недоступно");
        put(body,bar,26,track-22,556,44);
        put(body,text(min,12,MUTED,false,Gravity.CENTER_VERTICAL),34,legend-12,152,24);
        put(body,text("Норма",12,MUTED,false,Gravity.CENTER),237,legend-12,134,24);
        put(body,text(max,12,MUTED,false,Gravity.RIGHT|Gravity.CENTER_VERTICAL),422,legend-12,152,24);
    }
    private void showVolume(){
        volume.setVisibility(VISIBLE);meter.setVisibility(INVISIBLE);
        volumeHint.setText("Громкость: "+voice.volume()+"%");
        removeCallbacks(hideVolume);postDelayed(hideVolume,5000);
    }
    private void showMeter(){
        removeCallbacks(hideVolume);volume.setVisibility(GONE);meter.setVisibility(VISIBLE);
        volumeHint.setText("Мониторинг голоса");
    }
    @Override protected void onDetachedFromWindow(){removeCallbacks(hideVolume);super.onDetachedFromWindow();}
    @Override protected void onMeasure(int width,int height){
        int bound=MeasureSpec.getMode(height)==MeasureSpec.UNSPECIFIED?maxHeight:Math.min(maxHeight,MeasureSpec.getSize(height));
        super.onMeasure(width,MeasureSpec.makeMeasureSpec(Math.max(1,bound),MeasureSpec.AT_MOST));
    }
    void refresh(){
        int fx=voice.effect();
        if(fx!=drawn){
            for(int i=0;i<tiles.length;i++){
                boolean on=EFFECT[i]==fx;
                tiles[i].setBackground(box(on?0xff341b23:TILE,8,on?RED:EDGE));
                tiles[i].setSelected(on);icons[i].tint(on?RED:0xffb1b5c3);
                if(on) selected.setText(NAMES[i]);
            }
            drawn=fx;
        }
        AudioSession run=voice.active();
        boolean live=run!=null&&run.mic&&!run.stopping.get();
        status.setText(live?"● Включено":run==null?"Выключено":"Переход…");
        status.setTextColor(live?0xff72c9a7:MUTED);
        updating=true;monitor.setChecked(voice.monitor());volume.setProgress(voice.volume());updating=false;
        test.setText(voice.testing()?"Идёт тест…":"Тест голоса");
        double rms=live?run.outputRms:0;
        meter.setProgress(rms<=0?0:(int)Math.max(0,Math.min(100,(20*Math.log10(rms/32768)+60)*100/60)));
        int rate=run!=null?run.rate:voice.rate();
        indicator.setText(rate/1000+" kHz · Local DSP"+(live?" · RMS "+Math.round(rms):""));
    }
    private SeekBar slider(int progress,boolean enabled){
        SeekBar s=new SeekBar(getContext());
        LayerDrawable d=new LayerDrawable(new Drawable[]{box(0xff4e5159,2,0),
            new ClipDrawable(box(WHITE,2,0),Gravity.LEFT,ClipDrawable.HORIZONTAL)});
        d.setId(0,android.R.id.background);d.setId(1,android.R.id.progress);
        for(int i=0;i<2;i++){d.setLayerGravity(i,Gravity.CENTER_VERTICAL);d.setLayerHeight(i,Math.max(1,px(4)));}
        s.setProgressDrawable(d);
        ShapeDrawable dot=new ShapeDrawable(new OvalShape());
        dot.setIntrinsicWidth(px(20));dot.setIntrinsicHeight(px(20));dot.getPaint().setColor(0xff060607);
        s.setThumb(dot);s.setMax(100);s.setProgress(progress);s.setEnabled(enabled);
        return s;
    }
    private TextView button(String name,int color,int edge,Runnable callback){
        TextView t=text(name,12,WHITE,false,Gravity.CENTER);t.setBackground(box(color,20,edge));
        t.setOnClickListener(v->callback.run());return t;
    }
    private void divider(int y){View v=new View(getContext());v.setBackgroundColor(EDGE);put(body,v,34,y,540,1);}
    private void put(FrameLayout into,View child,int x,int y,int w,int h){place(into,child,x-17,y-2,w,h);}
    private void place(FrameLayout into,View child,int x,int y,int w,int h){
        FrameLayout.LayoutParams p=new FrameLayout.LayoutParams(Math.max(1,px(w)),Math.max(1,px(h)));
        p.leftMargin=px(x);p.topMargin=px(y);into.addView(child,p);
    }
    private TextView text(String value,int size,int color,boolean bold,int gravity){
        TextView t=new TextView(getContext());t.setText(value);t.setTextColor(color);t.setGravity(gravity);
        t.setTextSize(TypedValue.COMPLEX_UNIT_PX,size*scale);
        t.setTypeface(Typeface.create("sans-serif",bold?Typeface.BOLD:Typeface.NORMAL));
        t.setIncludeFontPadding(false);t.setSingleLine(true);return t;
    }
    private GradientDrawable box(int color,int corner,int outline){
        GradientDrawable b=new GradientDrawable();b.setColor(color);b.setCornerRadius(px(corner));
        if(outline!=0)b.setStroke(Math.max(1,px(1)),outline);return b;
    }
    private int px(int unit){return Math.round(unit*scale);}
}
