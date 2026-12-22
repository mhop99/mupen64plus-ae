package paulscode.android.mupen64plusae.input;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import paulscode.android.mupen64plusae.jni.CoreFragment;

/**
 * Reads USB HID joysticks directly with the Android USB Host API.
 * This is for pads that the system does not register as input devices.
 * The first pad found is player 1, the second is player 2, and so on.
 */
public class UsbJoystickController extends AbstractController
{
    private static final String TAG = "UsbJoystick";
    private static final String ACTION_USB_PERMISSION = "paulscode.android.mupen64plusae.USB_JOYSTICK_PERMISSION";

    // DragonRise "Generic USB Joystick"
    private static final int VENDOR_ID = 0x0079;
    private static final int PRODUCT_ID = 0x0006;

    private static final float DEADZONE = 0.15f;
    private static final float THRESHOLD = 0.5f;

    private static final Object sLock = new Object();
    private static final Handler sHandler = new Handler( Looper.getMainLooper() );
    private static final Map<String, UsbJoystickController> sReaders = new HashMap<>();
    private static final Set<String> sAsked = new HashSet<>();

    private static CoreFragment sCore;
    private static Context sContext;
    private static UsbManager sManager;
    private static BroadcastReceiver sReceiver;
    private static View sView;
    private static View.OnAttachStateChangeListener sViewListener;
    private static boolean sRunning = false;

    private static final Runnable sScanRunnable = new Runnable()
    {
        @Override
        public void run()
        {
            synchronized( sLock )
            {
                if( !sRunning )
                    return;
                scanLocked();
                sHandler.postDelayed( this, 2000 );
            }
        }
    };

    /**
     * Starts reading the USB joysticks for the current game.
     * It is safe to call this many times for the same game.
     */
    public static void start( CoreFragment coreFragment, View view )
    {
        if( coreFragment == null || view == null )
            return;

        synchronized( sLock )
        {
            if( sRunning && sCore == coreFragment )
                return;

            stopLocked();

            sContext = view.getContext().getApplicationContext();
            sManager = (UsbManager) sContext.getSystemService( Context.USB_SERVICE );
            if( sManager == null )
                return;

            sCore = coreFragment;
            sRunning = true;

            sReceiver = new BroadcastReceiver()
            {
                @Override
                public void onReceive( Context context, Intent intent )
                {
                    if( intent == null || intent.getAction() == null )
                        return;

                    if( ACTION_USB_PERMISSION.equals( intent.getAction() )
                            && !intent.getBooleanExtra( UsbManager.EXTRA_PERMISSION_GRANTED, false ) )
                    {
                        toast( "USB joystick: permission was refused" );
                    }

                    synchronized( sLock )
                    {
                        if( sRunning )
                            scanLocked();
                    }
                }
            };

            IntentFilter filter = new IntentFilter( ACTION_USB_PERMISSION );
            filter.addAction( UsbManager.ACTION_USB_DEVICE_DETACHED );
            if( Build.VERSION.SDK_INT >= 33 )
                sContext.registerReceiver( sReceiver, filter, Context.RECEIVER_NOT_EXPORTED );
            else
                sContext.registerReceiver( sReceiver, filter );

            // Stop when the game screen is really gone
            sView = view;
            sViewListener = new View.OnAttachStateChangeListener()
            {
                @Override
                public void onViewAttachedToWindow( View v )
                {
                }

                @Override
                public void onViewDetachedFromWindow( final View v )
                {
                    sHandler.postDelayed( new Runnable()
                    {
                        @Override
                        public void run()
                        {
                            if( !v.isAttachedToWindow() )
                                stop();
                        }
                    }, 1500 );
                }
            };
            view.addOnAttachStateChangeListener( sViewListener );

            sHandler.post( sScanRunnable );
        }
    }

    /** Stops all USB joystick readers. */
    public static void stop()
    {
        synchronized( sLock )
        {
            stopLocked();
        }
    }

    private static void stopLocked()
    {
        sRunning = false;
        sHandler.removeCallbacks( sScanRunnable );

        for( UsbJoystickController reader : sReaders.values() )
            reader.close();
        sReaders.clear();
        sAsked.clear();

        if( sReceiver != null && sContext != null )
        {
            try
            {
                sContext.unregisterReceiver( sReceiver );
            }
            catch( IllegalArgumentException ignored )
            {
            }
        }
        sReceiver = null;

        if( sView != null && sViewListener != null )
            sView.removeOnAttachStateChangeListener( sViewListener );
        sView = null;
        sViewListener = null;
        sCore = null;
    }

    private static void toast( final String message )
    {
        final Context context = sContext;
        if( context == null )
            return;

        sHandler.post( new Runnable()
        {
            @Override
            public void run()
            {
                Toast.makeText( context, message, Toast.LENGTH_LONG ).show();
            }
        } );
    }

    private static int firstFreePlayer()
    {
        for( int player = 1; player <= 4; player++ )
        {
            boolean used = false;
            for( UsbJoystickController reader : sReaders.values() )
            {
                if( reader.mPlayer == player )
                    used = true;
            }
            if( !used )
                return player;
        }
        return -1;
    }

    private static void scanLocked()
    {
        if( sManager == null || sCore == null )
            return;

        List<UsbDevice> found = new ArrayList<>();
        Set<String> foundNames = new HashSet<>();
        for( UsbDevice device : sManager.getDeviceList().values() )
        {
            if( device.getVendorId() == VENDOR_ID && device.getProductId() == PRODUCT_ID )
            {
                found.add( device );
                foundNames.add( device.getDeviceName() );
            }
        }

        Collections.sort( found, ( a, b ) -> a.getDeviceName().compareTo( b.getDeviceName() ) );

        // Remove readers whose device is gone or stopped
        List<String> toRemove = new ArrayList<>();
        for( Map.Entry<String, UsbJoystickController> entry : sReaders.entrySet() )
        {
            if( !foundNames.contains( entry.getKey() ) || !entry.getValue().mRunning )
                toRemove.add( entry.getKey() );
        }
        for( String name : toRemove )
        {
            UsbJoystickController reader = sReaders.remove( name );
            if( reader != null )
                reader.close();
            sAsked.remove( name );
        }
        sAsked.retainAll( foundNames );

        for( UsbDevice device : found )
        {
            String name = device.getDeviceName();
            if( sReaders.containsKey( name ) )
                continue;

            if( sManager.hasPermission( device ) )
            {
                int player = firstFreePlayer();
                if( player < 0 )
                    break;

                UsbJoystickController reader = new UsbJoystickController( sCore, sManager, device, player );
                sReaders.put( name, reader );
                reader.begin();
            }
            else if( !sAsked.contains( name ) )
            {
                sAsked.add( name );

                Intent intent = new Intent( ACTION_USB_PERMISSION );
                intent.setPackage( sContext.getPackageName() );
                int flags = Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0;
                PendingIntent pendingIntent = PendingIntent.getBroadcast( sContext, 0, intent, flags );
                sManager.requestPermission( device, pendingIntent );
            }
        }
    }

    // ------------------------------------------------------------------------------------------

    private final UsbManager mManager;
    private final UsbDevice mDevice;
    private final String mDeviceName;
    private final int mPlayer;
    private volatile boolean mRunning = true;

    /** The buttons this pad has pressed, so we never touch buttons from other sources */
    private final boolean[] mOwned = new boolean[NUM_N64_BUTTONS];
    private float mLastX = 0;
    private float mLastY = 0;
    private boolean mHasStick = false;
    private byte[] mLastRaw = new byte[0];
    private int mLogCount = 0;

    private UsbJoystickController( CoreFragment coreFragment, UsbManager manager, UsbDevice device, int player )
    {
        super( coreFragment );
        mManager = manager;
        mDevice = device;
        mDeviceName = device.getDeviceName();
        mPlayer = player;
        setPlayerNumber( player );
    }

    private void begin()
    {
        Thread thread = new Thread( new Runnable()
        {
            @Override
            public void run()
            {
                readLoop();
            }
        }, "UsbJoystick-P" + mPlayer );
        thread.setDaemon( true );
        thread.start();
    }

    private void close()
    {
        mRunning = false;
    }

    private void readLoop()
    {
        UsbDeviceConnection connection = null;
        UsbInterface hid = null;

        try
        {
            UsbEndpoint in = null;
            for( int i = 0; i < mDevice.getInterfaceCount() && in == null; i++ )
            {
                UsbInterface candidate = mDevice.getInterface( i );
                if( candidate.getInterfaceClass() != UsbConstants.USB_CLASS_HID )
                    continue;

                for( int e = 0; e < candidate.getEndpointCount(); e++ )
                {
                    UsbEndpoint endpoint = candidate.getEndpoint( e );
                    if( endpoint.getDirection() == UsbConstants.USB_DIR_IN
                            && endpoint.getType() == UsbConstants.USB_ENDPOINT_XFER_INT )
                    {
                        hid = candidate;
                        in = endpoint;
                        break;
                    }
                }
            }

            if( hid == null || in == null )
            {
                toast( "USB joystick: no input endpoint found" );
                return;
            }

            connection = mManager.openDevice( mDevice );
            if( connection == null )
            {
                toast( "USB joystick: cannot open the device" );
                return;
            }

            if( !connection.claimInterface( hid, true ) )
            {
                toast( "USB joystick: cannot take control of the device" );
                return;
            }

            // Ask the pad to describe its own report layout (HID report descriptor)
            byte[] descriptor = new byte[1024];
            int length = connection.controlTransfer( 0x81, 0x06, 0x2200, hid.getId(), descriptor, descriptor.length, 1000 );
            if( length <= 0 )
            {
                toast( "USB joystick: cannot read the button layout" );
                return;
            }

            HidReportParser parser = new HidReportParser( descriptor, length );
            int buttons = 0;
            int axes = 0;
            int hats = 0;
            for( HidReportParser.Field f : parser.fields )
            {
                if( f.kind == HidReportParser.KIND_BUTTON )
                    buttons++;
                else if( f.kind == HidReportParser.KIND_AXIS )
                    axes++;
                else if( f.kind == HidReportParser.KIND_HAT )
                    hats++;
            }
            Log.i( TAG, "P" + mPlayer + " layout: buttons=" + buttons + " axes=" + axes + " hats=" + hats
                    + " reportIds=" + parser.usesReportIds + " descriptorLength=" + length );
            toast( "USB joystick connected: player " + mPlayer + " (" + buttons + " buttons, " + axes + " axes, "
                    + hats + " hat)" );

            byte[] buffer = new byte[Math.max( in.getMaxPacketSize(), 64 )];
            long lastCheck = System.currentTimeMillis();

            while( mRunning )
            {
                int count = connection.bulkTransfer( in, buffer, buffer.length, 100 );
                if( count > 0 )
                {
                    handleReport( parser, buffer, count );
                }
                else if( count < 0 )
                {
                    long now = System.currentTimeMillis();
                    if( now - lastCheck > 1000 )
                    {
                        lastCheck = now;
                        if( !mManager.getDeviceList().containsKey( mDeviceName ) )
                            break;
                    }

                    try
                    {
                        Thread.sleep( 10 );
                    }
                    catch( InterruptedException ex )
                    {
                        break;
                    }
                }
            }
        }
        catch( Exception e )
        {
            Log.e( TAG, "P" + mPlayer + " reader failed", e );
        }
        finally
        {
            mRunning = false;
            releaseAll();

            if( connection != null )
            {
                try
                {
                    if( hid != null )
                        connection.releaseInterface( hid );
                }
                catch( Exception ignored )
                {
                }
                connection.close();
            }
        }
    }

    private static float normalize( HidReportParser.Field f, int value )
    {
        int range = f.logicalMax - f.logicalMin;
        if( range <= 0 )
            return 0;

        float n = ( (float) ( value - f.logicalMin ) / range ) * 2f - 1f;
        return Math.max( -1f, Math.min( 1f, n ) );
    }

    private static float applyDeadzone( float v )
    {
        if( Math.abs( v ) <= DEADZONE )
            return 0;
        return Math.signum( v ) * ( Math.abs( v ) - DEADZONE ) / ( 1f - DEADZONE );
    }

    /** Default button layout. Button numbers are the order shown by the pad (1 is the first button). */
    private static int mapButton( int usage )
    {
        switch( usage )
        {
            case 1: return BTN_A;
            case 2: return BTN_B;
            case 3: return CPD_D;
            case 4: return CPD_L;
            case 5: return BTN_L;
            case 6: return BTN_R;
            case 7: return BTN_Z;
            case 8: return BTN_Z;
            case 9: return CPD_U;
            case 10: return START;
            case 11: return CPD_R;
            default: return -1;
        }
    }

    private void handleReport( HidReportParser parser, byte[] data, int length )
    {
        // Keep a short log of the raw reports to help with debugging
        if( mLogCount < 100 )
        {
            boolean same = mLastRaw.length == length;
            for( int i = 0; same && i < length; i++ )
            {
                if( mLastRaw[i] != data[i] )
                    same = false;
            }

            if( !same )
            {
                StringBuilder hex = new StringBuilder();
                for( int i = 0; i < length; i++ )
                    hex.append( String.format( "%02X ", data[i] & 0xFF ) );
                Log.i( TAG, "P" + mPlayer + " raw: " + hex.toString().trim() );
                mLastRaw = new byte[length];
                System.arraycopy( data, 0, mLastRaw, 0, length );
                mLogCount++;
            }
        }

        boolean[] now = new boolean[NUM_N64_BUTTONS];
        float stickX = 0;
        float stickY = 0;
        float rightX = 0;
        float rightY = 0;
        boolean hasStick = false;
        boolean hasRightX = false;
        boolean hasRightY = false;
        int hatDirection = -1;

        for( HidReportParser.Field f : parser.fields )
        {
            if( f.kind == HidReportParser.KIND_OTHER )
                continue;

            int value = parser.readValue( f, data, length );
            if( value == Integer.MIN_VALUE )
                continue;

            if( f.kind == HidReportParser.KIND_BUTTON )
            {
                int index = mapButton( f.usage );
                if( index >= 0 && value != 0 )
                    now[index] = true;
            }
            else if( f.kind == HidReportParser.KIND_HAT )
            {
                int h = value - f.logicalMin;
                int count = f.logicalMax - f.logicalMin + 1;
                if( h >= 0 && h < count )
                {
                    if( count == 8 )
                        hatDirection = h;
                    else if( count == 4 )
                        hatDirection = h * 2;
                }
            }
            else if( f.kind == HidReportParser.KIND_AXIS )
            {
                float n = normalize( f, value );
                switch( f.usage )
                {
                    case 0x30:
                        stickX = n;
                        hasStick = true;
                        break;
                    case 0x31:
                        stickY = -n; // up is positive for the N64 stick
                        hasStick = true;
                        break;
                    case 0x32:
                    case 0x33:
                        if( !hasRightX )
                        {
                            rightX = n;
                            hasRightX = true;
                        }
                        break;
                    case 0x34:
                    case 0x35:
                        if( !hasRightY )
                        {
                            rightY = -n;
                            hasRightY = true;
                        }
                        break;
                    default:
                        break;
                }
            }
        }

        // D-pad: from the hat switch, or from the main stick if the pad has no hat
        boolean up = false;
        boolean right = false;
        boolean down = false;
        boolean left = false;
        if( hatDirection >= 0 )
        {
            up = hatDirection == 7 || hatDirection == 0 || hatDirection == 1;
            right = hatDirection >= 1 && hatDirection <= 3;
            down = hatDirection >= 3 && hatDirection <= 5;
            left = hatDirection >= 5 && hatDirection <= 7;
        }
        else if( hasStick )
        {
            right = stickX > THRESHOLD;
            left = stickX < -THRESHOLD;
            up = stickY > THRESHOLD;
            down = stickY < -THRESHOLD;
        }
        now[DPD_U] |= up;
        now[DPD_R] |= right;
        now[DPD_D] |= down;
        now[DPD_L] |= left;

        // Second stick: C buttons
        if( hasRightX )
        {
            now[CPD_R] |= rightX > THRESHOLD;
            now[CPD_L] |= rightX < -THRESHOLD;
        }
        if( hasRightY )
        {
            now[CPD_U] |= rightY > THRESHOLD;
            now[CPD_D] |= rightY < -THRESHOLD;
        }

        boolean changed = false;
        for( int i = 0; i < NUM_N64_BUTTONS; i++ )
        {
            if( now[i] != mOwned[i] )
            {
                mState.buttons[i] = now[i];
                mOwned[i] = now[i];
                changed = true;
            }
        }

        if( hasStick )
        {
            float ax = applyDeadzone( stickX );
            float ay = applyDeadzone( stickY );
            if( ax != mLastX || ay != mLastY )
            {
                mState.axisFractionX = ax;
                mState.axisFractionY = ay;
                mLastX = ax;
                mLastY = ay;
                mHasStick = true;
                changed = true;
            }
        }

        if( changed )
            notifyChanged( false );
    }

    /** Releases everything this pad was holding down. */
    private void releaseAll()
    {
        try
        {
            for( int i = 0; i < NUM_N64_BUTTONS; i++ )
            {
                if( mOwned[i] )
                {
                    mState.buttons[i] = false;
                    mOwned[i] = false;
                }
            }
            if( mHasStick )
            {
                mState.axisFractionX = 0;
                mState.axisFractionY = 0;
                mLastX = 0;
                mLastY = 0;
            }
            notifyChanged( false );
        }
        catch( Exception ignored )
        {
        }
    }
}
