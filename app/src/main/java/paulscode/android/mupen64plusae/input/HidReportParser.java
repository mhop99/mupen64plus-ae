package paulscode.android.mupen64plusae.input;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A small HID report descriptor parser for gamepads and joysticks.
 * It only reads "Input" fields (buttons, axes, hat switches).
 * It has no Android dependencies, so it is easy to test.
 */
final class HidReportParser
{
    static final int KIND_OTHER = 0;
    static final int KIND_BUTTON = 1;
    static final int KIND_AXIS = 2;
    static final int KIND_HAT = 3;

    static final class Field
    {
        int reportId;
        int bitOffset;
        int bitSize;
        int usagePage;
        int usage;
        int logicalMin;
        int logicalMax;
        int kind;
    }

    final List<Field> fields = new ArrayList<>();
    boolean usesReportIds = false;

    private static final class Globals
    {
        int usagePage;
        int logicalMin;
        int logicalMax;
        int reportSize;
        int reportCount;
        int reportId;

        Globals copy()
        {
            Globals g = new Globals();
            g.usagePage = usagePage;
            g.logicalMin = logicalMin;
            g.logicalMax = logicalMax;
            g.reportSize = reportSize;
            g.reportCount = reportCount;
            g.reportId = reportId;
            return g;
        }
    }

    HidReportParser( byte[] d, int length )
    {
        parse( d, length );
    }

    private static int readItemValue( byte[] d, int pos, int size, boolean signed )
    {
        int v = 0;
        for( int i = 0; i < size; i++ )
        {
            v |= ( d[pos + i] & 0xFF ) << ( 8 * i );
        }
        if( signed && size > 0 && size < 4 )
        {
            int shift = 32 - 8 * size;
            v = ( v << shift ) >> shift;
        }
        return v;
    }

    private void parse( byte[] d, int length )
    {
        Globals g = new Globals();
        List<Globals> stack = new ArrayList<>();
        List<Integer> usages = new ArrayList<>();
        int usageMin = 0;
        int usageMax = 0;
        boolean haveRange = false;
        Map<Integer, Integer> offsets = new HashMap<>();

        int pos = 0;
        while( pos < length )
        {
            int prefix = d[pos] & 0xFF;
            pos++;

            // Long items are not used by normal gamepads, skip them
            if( prefix == 0xFE )
            {
                if( pos + 1 >= length )
                    break;
                int dataSize = d[pos] & 0xFF;
                pos += 2 + dataSize;
                continue;
            }

            int size = prefix & 0x03;
            if( size == 3 )
                size = 4;
            int type = ( prefix >> 2 ) & 0x03;
            int tag = ( prefix >> 4 ) & 0x0F;

            if( pos + size > length )
                break;

            int unsignedValue = readItemValue( d, pos, size, false );
            int signedValue = readItemValue( d, pos, size, true );
            pos += size;

            if( type == 1 ) // Global
            {
                switch( tag )
                {
                    case 0x0: g.usagePage = unsignedValue; break;
                    case 0x1: g.logicalMin = signedValue; break;
                    case 0x2:
                        // Some devices write a max like 255 in one byte, which is negative if signed
                        g.logicalMax = ( g.logicalMin < 0 ) ? signedValue : unsignedValue;
                        break;
                    case 0x7: g.reportSize = unsignedValue; break;
                    case 0x8:
                        g.reportId = unsignedValue;
                        usesReportIds = true;
                        break;
                    case 0x9: g.reportCount = unsignedValue; break;
                    case 0xA: stack.add( g.copy() ); break;
                    case 0xB:
                        if( !stack.isEmpty() )
                            g = stack.remove( stack.size() - 1 );
                        break;
                    default: break;
                }
            }
            else if( type == 2 ) // Local
            {
                switch( tag )
                {
                    case 0x0: usages.add( unsignedValue ); break;
                    case 0x1: usageMin = unsignedValue; haveRange = true; break;
                    case 0x2: usageMax = unsignedValue; haveRange = true; break;
                    default: break;
                }
            }
            else if( type == 0 ) // Main
            {
                if( tag == 0x8 ) // Input
                {
                    boolean isConstant = ( unsignedValue & 0x01 ) != 0;
                    boolean isVariable = ( unsignedValue & 0x02 ) != 0;

                    Integer offsetObj = offsets.get( g.reportId );
                    int offset = offsetObj == null ? 0 : offsetObj;

                    if( !isConstant && isVariable )
                    {
                        for( int i = 0; i < g.reportCount; i++ )
                        {
                            int usage = 0;
                            if( !usages.isEmpty() )
                            {
                                usage = i < usages.size() ? usages.get( i ) : usages.get( usages.size() - 1 );
                            }
                            else if( haveRange )
                            {
                                usage = Math.min( usageMin + i, usageMax );
                            }

                            Field f = new Field();
                            f.reportId = g.reportId;
                            f.bitOffset = offset + i * g.reportSize;
                            f.bitSize = g.reportSize;
                            f.usagePage = g.usagePage;
                            f.usage = usage;
                            f.logicalMin = g.logicalMin;
                            f.logicalMax = g.logicalMax;

                            if( g.usagePage == 0x09 )
                                f.kind = KIND_BUTTON;
                            else if( g.usagePage == 0x01 && usage == 0x39 )
                                f.kind = KIND_HAT;
                            else if( g.usagePage == 0x01 && usage >= 0x30 && usage <= 0x38 )
                                f.kind = KIND_AXIS;
                            else
                                f.kind = KIND_OTHER;

                            fields.add( f );
                        }
                    }

                    offsets.put( g.reportId, offset + g.reportSize * g.reportCount );
                }

                // After every main item the local items are cleared
                usages.clear();
                usageMin = 0;
                usageMax = 0;
                haveRange = false;
            }
        }
    }

    /**
     * Reads a field value from a raw report.
     * If the descriptor uses report ids, the first byte of the report is the id.
     *
     * @return the value, or Integer.MIN_VALUE if the field is not in this report
     */
    int readValue( Field f, byte[] report, int length )
    {
        int start = 0;
        if( usesReportIds )
        {
            if( length < 1 || ( report[0] & 0xFF ) != f.reportId )
                return Integer.MIN_VALUE;
            start = 1;
        }

        long value = 0;
        for( int i = 0; i < f.bitSize; i++ )
        {
            int bit = f.bitOffset + i;
            int byteIndex = start + ( bit >> 3 );
            if( byteIndex >= length )
                return Integer.MIN_VALUE;
            if( ( ( report[byteIndex] >> ( bit & 7 ) ) & 1 ) != 0 )
                value |= 1L << i;
        }

        if( f.logicalMin < 0 && f.bitSize > 0 && f.bitSize < 32 )
        {
            long signBit = 1L << ( f.bitSize - 1 );
            if( ( value & signBit ) != 0 )
                value -= ( 1L << f.bitSize );
        }
        return (int) value;
    }
}
