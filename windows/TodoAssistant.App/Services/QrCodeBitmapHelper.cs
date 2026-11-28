using System.Runtime.InteropServices.WindowsRuntime;
using Microsoft.UI.Xaml.Media.Imaging;
using Net.Codecrete.QrCodeGenerator;

namespace TodoAssistant.App.Services;

/// <summary>
/// Pure-C# QR code rasterizer producing crisp WriteableBitmap images for WinUI 3 Image controls.
/// </summary>
public static class QrCodeBitmapHelper
{
    public static WriteableBitmap RenderQrBitmap(
        string content,
        int targetSizePx = 280,
        int quietZoneModules = 4)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(content);

        QrCode qr = QrCode.EncodeText(content, QrCode.Ecc.Medium);
        int totalModules = qr.Size + quietZoneModules * 2;
        int scale = Math.Max(2, targetSizePx / totalModules);
        int pixelSize = totalModules * scale;

        var bitmap = new WriteableBitmap(pixelSize, pixelSize);
        byte[] pixels = new byte[pixelSize * pixelSize * 4];
        // Initialize all pixels to opaque white (BGRA32: 255, 255, 255, 255).
        Array.Fill(pixels, (byte)255);

        for (int my = 0; my < qr.Size; my++)
        {
            for (int mx = 0; mx < qr.Size; mx++)
            {
                if (!qr.GetModule(mx, my))
                {
                    continue;
                }

                int startX = (mx + quietZoneModules) * scale;
                int startY = (my + quietZoneModules) * scale;
                for (int dy = 0; dy < scale; dy++)
                {
                    int rowOffset = (startY + dy) * pixelSize * 4;
                    for (int dx = 0; dx < scale; dx++)
                    {
                        int idx = rowOffset + (startX + dx) * 4;
                        pixels[idx] = 0;       // B
                        pixels[idx + 1] = 0;   // G
                        pixels[idx + 2] = 0;   // R
                        pixels[idx + 3] = 255; // A
                    }
                }
            }
        }

        using Stream stream = bitmap.PixelBuffer.AsStream();
        stream.Write(pixels, 0, pixels.Length);
        bitmap.Invalidate();
        return bitmap;
    }
}
